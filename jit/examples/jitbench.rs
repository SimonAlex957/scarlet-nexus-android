//! Offline JIT check (development only): map a PE file the way the loader does, decode and
//! compile a list of functions for AArch64 with two code generation variants, and compare.
//!
//!   cargo run --release --example jitbench -- GAME.exe TARGETS.txt
//!
//! TARGETS.txt: one hex VA per line (e.g. the functions in a device code cache).
//! Reports code bytes per variant, functions where dirty-register tracking fell back, and how
//! many indirect `jmp`s were recognised as `switch` jump tables. Set W64_JIT_JUMP_TABLES=0 /
//! W64_JIT_DIRTY=0 to compare against the code without them (the "off" column is always
//! without dirty tracking).

use cranelift_codegen::settings::{self, Configurable};
use cfjit::decoder::{decode_function, MappedPe};
use cfjit::lower::compile_function_inner;
use std::time::Instant;

fn rd16(b: &[u8], o: usize) -> usize { u16::from_le_bytes([b[o], b[o + 1]]) as usize }
fn rd32(b: &[u8], o: usize) -> usize { u32::from_le_bytes(b[o..o + 4].try_into().unwrap()) as usize }

fn map_image(file: &[u8]) -> (u64, Vec<u8>) {
    let pe = rd32(file, 0x3c);
    let nsec = rd16(file, pe + 6);
    let opt = pe + 24;
    let opt_size = rd16(file, pe + 20);
    let base = u64::from_le_bytes(file[opt + 24..opt + 32].try_into().unwrap());
    let size_img = rd32(file, opt + 56);
    let size_hdr = rd32(file, opt + 60);
    let mut img = vec![0u8; size_img];
    img[..size_hdr].copy_from_slice(&file[..size_hdr]);
    for i in 0..nsec {
        let sh = opt + opt_size + i * 40;
        let (vsz, va, rsz, rp) = (rd32(file, sh + 8), rd32(file, sh + 12), rd32(file, sh + 16), rd32(file, sh + 20));
        let n = rsz.min(vsz.max(rsz)).min(file.len().saturating_sub(rp)).min(size_img - va);
        img[va..va + n].copy_from_slice(&file[rp..rp + n]);
    }
    (base, img)
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let file = std::fs::read(&args[1]).expect("read exe");
    let targets: Vec<u64> = std::fs::read_to_string(&args[2])
        .expect("read targets")
        .lines()
        .filter_map(|l| u64::from_str_radix(l.trim(), 16).ok())
        .collect();
    let limit: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(usize::MAX);
    let (base, img) = map_image(&file);
    let pe = unsafe { MappedPe::from_memory(base, img.as_ptr(), img.len()) };

    let mut fb = settings::builder();
    fb.set("opt_level", "speed").unwrap();
    fb.set("is_pic", "false").unwrap();
    fb.set("enable_verifier", if std::env::var("VERIFY").is_ok() { "true" } else { "false" }).unwrap();
    let mut ib = cranelift_codegen::isa::lookup_by_name("aarch64-unknown-linux-gnu").unwrap();
    ib.enable("has_lse").unwrap();
    let isa = ib.finish(settings::Flags::new(fb)).unwrap();

    let (mut n, mut bytes_off, mut bytes_on, mut fallbacks, mut errs) = (0usize, 0usize, 0usize, 0usize, 0usize);
    let (mut ind_jmps, mut tables, mut cases) = (0usize, 0usize, 0usize);
    let t0 = Instant::now();
    for &t in targets.iter().take(limit) {
        let Ok(d) = decode_function(&pe, t, 0) else { errs += 1; continue };
        ind_jmps += d
            .instructions
            .values()
            .filter(|i| i.flow_control() == iced_x86::FlowControl::IndirectBranch && i.op0_kind() == iced_x86::OpKind::Register)
            .count();
        if std::env::var("DUMP_JMPS").is_ok() {
            use iced_x86::Formatter;
            let mut f = iced_x86::IntelFormatter::new();
            let pcs: Vec<u64> = d.instructions.keys().copied().collect();
            for (k, &p) in pcs.iter().enumerate() {
                let i = &d.instructions[&p];
                if i.flow_control() == iced_x86::FlowControl::IndirectBranch && i.op0_kind() == iced_x86::OpKind::Register {
                    println!("-- fn 0x{t:x} jmp at 0x{p:x} table={}", d.jump_tables.contains_key(&p));
                    for &q in &pcs[k.saturating_sub(std::env::var("DUMP_JMPS").ok().and_then(|v| v.parse().ok()).unwrap_or(9))..=k] {
                        let mut out = String::new();
                        f.format(&d.instructions[&q], &mut out);
                        println!("   {q:x}: {out}");
                    }
                }
            }
        }
        tables += d.jump_tables.len();
        cases += d.jump_tables.values().map(|v| v.len()).sum::<usize>();
        let off = match compile_function_inner(&d, 0, true, isa.as_ref(), false) {
            Ok(Some(c)) => c,
            _ => { errs += 1; continue }
        };
        match compile_function_inner(&d, 0, true, isa.as_ref(), true) {
            Ok(Some(c)) => bytes_on += c.bytes.len(),
            Ok(None) => {
                fallbacks += 1;
                bytes_on += off.bytes.len();
                if fallbacks <= 20 {
                    println!("fallback 0x{t:x} ({} insns)", d.instructions.len());
                }
            }
            Err(e) => { errs += 1; println!("err 0x{t:x}: {e}"); continue }
        }
        bytes_off += off.bytes.len();
        n += 1;
        if n % 10000 == 0 {
            eprintln!("{n} functions, {:.0} s", t0.elapsed().as_secs_f64());
        }
    }
    println!(
        "{n} functions ({errs} errors): dirty off {:.1} MB, on {:.1} MB ({:+.2}%), fallbacks {fallbacks}",
        bytes_off as f64 / 1e6,
        bytes_on as f64 / 1e6,
        (bytes_on as f64 / bytes_off as f64 - 1.0) * 100.0
    );
    println!("jmp reg: {ind_jmps}, recognised switch tables: {tables} ({cases} entries)");
}
