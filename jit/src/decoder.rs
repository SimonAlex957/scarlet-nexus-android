//! PE64 `.pdata` unwind-range parser & `iced-x86` CFG function decoder.
//! Operates directly on the user's mapped PE image in RAM (zero game bytes in repo).

use iced_x86::{Decoder, DecoderOptions, FlowControl, Instruction, Mnemonic, OpKind, Register};
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque};

#[derive(Clone, Debug)]
pub struct MappedPe {
    pub base: u64,
    pub bytes: *const u8,
    pub size: usize,
    /// Sorted non-overlapping `(lo, hi)` `.pdata` RUNTIME_FUNCTION ranges (absolute VAs).
    pub pdata: Vec<(u64, u64)>,
    /// For each `pdata` range, the start VA of the function it belongs to. MSVC splits many
    /// functions into several ranges (UNW_FLAG_CHAININFO "chunks", often adjacent and hot);
    /// the chain leads to the primary range, whose start is the root.
    pub pdata_root: Vec<u64>,
    /// Function start VAs whose `.pdata` unwind info carries UNW_FLAG_EHANDLER or UNW_FLAG_UHANDLER.
    pub eh_funcs: HashSet<u64>,
    pub code_lo: u64,
    pub code_hi: u64,
}
unsafe impl Send for MappedPe {}
unsafe impl Sync for MappedPe {}

impl MappedPe {
    /// Parse PE64 headers directly from the mapped image in memory.
    pub unsafe fn from_memory(base: u64, bytes: *const u8, size: usize) -> Self {
        let mut pdata = Vec::new();
        let mut pdata_root = Vec::new();
        let mut eh_funcs = HashSet::new();
        let mut code_lo = base.saturating_add(0x1000);
        let mut code_hi = base.saturating_add(size as u64);

        let slice = core::slice::from_raw_parts(bytes, size);
        if size >= 0x40 && &slice[0..2] == b"MZ" {
            let e_lfanew = u32::from_le_bytes(slice[0x3c..0x40].try_into().unwrap()) as usize;
            if e_lfanew + 24 + 240 <= size && &slice[e_lfanew..e_lfanew + 4] == b"PE\0\0" {
                let num_sec = u16::from_le_bytes(slice[e_lfanew + 6..e_lfanew + 8].try_into().unwrap()) as usize;
                let opt_size = u16::from_le_bytes(slice[e_lfanew + 20..e_lfanew + 22].try_into().unwrap()) as usize;
                let opt = e_lfanew + 24;
                let magic = u16::from_le_bytes(slice[opt..opt + 2].try_into().unwrap());
                if magic == 0x20b && opt + 112 + 32 <= size {
                    // DataDirectory[3] = Exception Directory (.pdata)
                    let dd_off = opt + 112 + 3 * 8;
                    let exc_rva = u32::from_le_bytes(slice[dd_off..dd_off + 4].try_into().unwrap()) as usize;
                    let exc_sz = u32::from_le_bytes(slice[dd_off + 4..dd_off + 8].try_into().unwrap()) as usize;
                    if exc_rva > 0 && exc_rva + exc_sz <= size {
                        let count = exc_sz / 12;
                        pdata.reserve(count);
                        let mut parent: HashMap<u64, u64> = HashMap::new();
                        for i in 0..count {
                            let off = exc_rva + i * 12;
                            let beg = u32::from_le_bytes(slice[off..off + 4].try_into().unwrap()) as u64;
                            let end = u32::from_le_bytes(slice[off + 4..off + 8].try_into().unwrap()) as u64;
                            let unw = u32::from_le_bytes(slice[off + 8..off + 12].try_into().unwrap()) as usize;
                            if beg < end && (end as usize) <= size {
                                pdata.push((base + beg, base + end));
                                if unw > 0 && unw + 4 <= size {
                                    let flags = (slice[unw] >> 3) & 0x1f;
                                    if (flags & 0x03) != 0 {
                                        eh_funcs.insert(base + beg);
                                    }
                                    if (flags & 0x04) != 0 {
                                        // UNWIND_INFO: 4 header bytes, CountOfCodes 2-byte codes
                                        // (padded to an even count), then the parent RUNTIME_FUNCTION.
                                        let codes = slice[unw + 2] as usize;
                                        let co = unw + 4 + ((codes + 1) & !1) * 2;
                                        if co + 4 <= size {
                                            let pb = u32::from_le_bytes(slice[co..co + 4].try_into().unwrap()) as u64;
                                            if pb != beg {
                                                parent.insert(base + beg, base + pb);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        pdata.sort_unstable_by_key(|&(lo, _)| lo);
                        pdata_root = pdata
                            .iter()
                            .map(|&(lo, _)| {
                                let mut r = lo;
                                for _ in 0..32 {
                                    match parent.get(&r) {
                                        Some(&p) => r = p,
                                        None => break,
                                    }
                                }
                                r
                            })
                            .collect();
                    }
                    // Find executable section bounds
                    let sec_off = opt + opt_size;
                    let mut min_x = u64::MAX;
                    let mut max_x = 0u64;
                    for s in 0..num_sec {
                        let o = sec_off + s * 40;
                        if o + 40 > size {
                            break;
                        }
                        let vsize = u32::from_le_bytes(slice[o + 8..o + 12].try_into().unwrap()) as u64;
                        let rva = u32::from_le_bytes(slice[o + 12..o + 16].try_into().unwrap()) as u64;
                        let chars = u32::from_le_bytes(slice[o + 36..o + 40].try_into().unwrap());
                        if (chars & 0x2000_0000) != 0 {
                            min_x = min_x.min(base + rva);
                            max_x = max_x.max(base + rva + vsize);
                        }
                    }
                    if min_x < max_x {
                        code_lo = min_x;
                        code_hi = max_x;
                    }
                }
            }
        }

        Self {
            base,
            bytes,
            size,
            pdata,
            pdata_root,
            eh_funcs,
            code_lo,
            code_hi,
        }
    }

    #[inline]
    pub fn contains_code(&self, va: u64) -> bool {
        va >= self.code_lo && va < self.code_hi
    }

    #[inline]
    pub fn is_eh_entry(&self, va: u64) -> bool {
        self.eh_funcs.contains(&va)
    }

    /// Start VA of the function (all its `.pdata` chunks) that contains `va`, if any.
    pub fn function_root(&self, va: u64) -> Option<u64> {
        let idx = self.pdata.partition_point(|&(lo, _)| lo <= va);
        if idx == 0 {
            return None;
        }
        let (lo, hi) = self.pdata[idx - 1];
        if va >= lo && va < hi {
            self.pdata_root.get(idx - 1).copied()
        } else {
            None
        }
    }

    /// Return the `.pdata` `[lo, hi)` span containing `va`, if any.
    pub fn pdata_range_for(&self, va: u64) -> Option<(u64, u64)> {
        let idx = self.pdata.partition_point(|&(lo, _)| lo <= va);
        if idx == 0 {
            return None;
        }
        let (lo, hi) = self.pdata[idx - 1];
        if va >= lo && va < hi {
            Some((lo, hi))
        } else {
            None
        }
    }

    #[inline]
    pub fn slice_from(&self, va: u64, max_len: usize) -> Option<&[u8]> {
        if va < self.base {
            return None;
        }
        let off = (va - self.base) as usize;
        if off >= self.size {
            return None;
        }
        let avail = (self.size - off).min(max_len);
        Some(unsafe { core::slice::from_raw_parts(self.bytes.add(off), avail) })
    }
}

#[derive(Debug)]
pub struct DecodedFunction {
    pub entry: u64,
    pub bound_lo: u64,
    pub bound_hi: u64,
    pub instructions: BTreeMap<u64, Instruction>,
    /// Basic-block entry PCs (entry + all internal branch targets + post-branch fallthroughs).
    pub block_starts: BTreeSet<u64>,
    /// `jmp reg` PCs recognised as `switch` jumps, with the in-function targets of their table.
    pub jump_tables: HashMap<u64, Vec<u64>>,
}

/// What the forward evaluation in `find_jump_table` knows about a register.
#[derive(Clone, Copy, PartialEq, Debug)]
enum Sym {
    Unknown,
    /// value at the start of the window
    Init(Register),
    Const(u64),
    /// a 32-bit entry of the table at `table`, signed or not, with `n` entries
    Entry { table: Addr, signed: bool, n: usize },
    /// `Entry` plus a base
    Target { table: Addr, signed: bool, n: usize, plus: Addr },
}

#[derive(Clone, Copy, PartialEq, Debug)]
enum Addr {
    Abs(u64),
    /// initial value of the register plus a displacement
    InitPlus(Register, u64),
}

/// Recognise a `switch` dispatch ending in the indirect `jmp reg` at `jmp_pc` and return the
/// targets of its table. Handles what MSVC and clang emit:
///
/// ```text
///     cmp   idx, N-1 ; ja default            (or jae with N)
///   [ movzx idx, byte [base + idx + bytes] ]       two-level table
///     mov   e<t>, dword [base + idx*4 + table]     u32 RVAs, base = image base (MSVC)
///     add   <t>, base ; jmp <t>
///
///     lea   rT, [table] ; movsxd <t>, dword [rT + idx*4] ; add <t>, rT ; jmp <t>   (i32 offsets)
/// ```
///
/// by evaluating the up to 64 instructions before the `jmp` (fallthrough predecessors only)
/// with symbolic register values. A base register that is not set in that window and is added
/// back as it was is taken to be the image base (MSVC loads `__ImageBase` once per function).
/// The table is used only if every entry lies in the same function. The lowering still checks
/// the computed target at run time, so a wrong match costs speed, never correctness.
fn find_jump_table(
    pe: &MappedPe,
    insns: &BTreeMap<u64, Instruction>,
    fall_pred: &HashMap<u64, u64>,
    jmp_pc: u64,
    in_bounds: &dyn Fn(u64) -> bool,
) -> Option<Vec<u64>> {
    let jmp = insns.get(&jmp_pc)?;
    if jmp.op0_kind() != OpKind::Register || !jmp.op0_register().is_gpr64() {
        return None;
    }
    let mut window = vec![jmp_pc];
    let mut cur = jmp_pc;
    while window.len() < 64 {
        match fall_pred.get(&cur) {
            Some(&p) if insns.contains_key(&p) => {
                window.push(p);
                cur = p;
            }
            _ => break,
        }
    }
    window.reverse();

    let mut regs: HashMap<Register, Sym> = HashMap::new();
    let mut bound: HashMap<Register, usize> = HashMap::new();
    // register -> register it was copied from (same value, as far as the index goes)
    let mut alias: HashMap<Register, Register> = HashMap::new();
    // `cmp reg, imm` whose flags are still current
    let mut pending_cmp: Option<(Register, i64)> = None;
    let get = |regs: &HashMap<Register, Sym>, r: Register| -> Sym {
        regs.get(&r.full_register()).copied().unwrap_or(Sym::Init(r.full_register()))
    };
    let addr_of = |sym: Sym, disp: u64| -> Option<Addr> {
        match sym {
            Sym::Const(c) => Some(Addr::Abs(c.wrapping_add(disp))),
            Sym::Init(r) => Some(Addr::InitPlus(r, disp)),
            _ => None,
        }
    };
    let resolve = |a: Addr| -> u64 {
        match a {
            Addr::Abs(v) => v,
            Addr::InitPlus(_, d) => pe.base.wrapping_add(d),
        }
    };
    let mut factory = iced_x86::InstructionInfoFactory::new();
    for &pc in &window {
        let ins = &insns[&pc];
        let m = ins.mnemonic();
        if pc == jmp_pc {
            let Sym::Target { table, signed, n, plus } = get(&regs, ins.op0_register()) else { return None };
            // an unset base added back to its own table: the image base
            let ok = match (table, plus) {
                (Addr::Abs(_), Addr::Abs(_)) => true,
                (Addr::InitPlus(r, _), Addr::InitPlus(q, 0)) => r == q,
                _ => false,
            };
            if !ok {
                return None;
            }
            let table = resolve(table);
            let plus = resolve(plus);
            let raw = pe.slice_from(table, n * 4)?;
            if raw.len() < n * 4 {
                return None;
            }
            let mut out = Vec::with_capacity(n);
            for i in 0..n {
                let e = u32::from_le_bytes(raw[i * 4..i * 4 + 4].try_into().unwrap());
                let t = if signed { plus.wrapping_add(e as i32 as i64 as u64) } else { plus.wrapping_add(e as u64) };
                if !in_bounds(t) || !pe.contains_code(t) {
                    return None;
                }
                out.push(t);
            }
            return Some(out);
        }
        let r0 = if ins.op_count() > 0 && ins.op0_kind() == OpKind::Register { ins.op0_register().full_register() } else { Register::None };
        if matches!(m, Mnemonic::Ja | Mnemonic::Jae) {
            if let Some((c, imm)) = pending_cmp {
                let n = if m == Mnemonic::Ja { imm + 1 } else { imm };
                if (1..=4096).contains(&n) {
                    let root = alias.get(&c).copied().unwrap_or(c);
                    let same: Vec<Register> = alias.iter().filter(|(_, &v)| v == root).map(|(&k, _)| k).collect();
                    for r in same.into_iter().chain([c, root]) {
                        bound.insert(r, n as usize);
                    }
                }
            }
            continue;
        }
        let rmod = ins.rflags_modified();
        if rmod != 0 {
            pending_cmp = None;
        }
        // registers this instruction writes (op0 for the forms handled below, else from iced)
        let written: Vec<Register> = factory
            .info(ins)
            .used_registers()
            .iter()
            .filter(|ur| {
                matches!(
                    ur.access(),
                    iced_x86::OpAccess::Write | iced_x86::OpAccess::CondWrite | iced_x86::OpAccess::ReadWrite | iced_x86::OpAccess::ReadCondWrite
                ) && ur.register().is_gpr()
            })
            .map(|ur| ur.register().full_register())
            .collect();
        for &w in &written {
            // copies of the old value are no longer copies of this register
            alias.retain(|_, v| *v != w);
            alias.remove(&w);
        }
        let mem_simple = ins.op_count() > 1 && ins.op1_kind() == OpKind::Memory && ins.memory_base() != Register::None
            && ins.memory_base() != Register::RIP && ins.memory_index() != Register::None && ins.segment_prefix() == Register::None;
        let mut handled = true;
        match m {
            Mnemonic::Cmp
                if r0 != Register::None
                    && matches!(
                        ins.op1_kind(),
                        OpKind::Immediate8 | OpKind::Immediate8to32 | OpKind::Immediate8to64 | OpKind::Immediate32 | OpKind::Immediate32to64
                    ) =>
            {
                pending_cmp = Some((r0, ins.immediate(1) as i64));
            }
            Mnemonic::Cdqe => {
                // rax = sign-extended eax: same index
                regs.insert(Register::RAX, Sym::Unknown);
            }
            Mnemonic::Lea if r0 != Register::None && ins.is_ip_rel_memory_operand() => {
                regs.insert(r0, Sym::Const(ins.ip_rel_memory_address()));
                bound.remove(&r0);
            }
            Mnemonic::Mov | Mnemonic::Movsxd | Mnemonic::Movzx
                if r0 != Register::None && ins.op1_kind() == OpKind::Register && ins.op1_register().is_gpr() =>
            {
                let src = ins.op1_register();
                let v = if m == Mnemonic::Mov && src.is_gpr64() { get(&regs, src) } else { Sym::Unknown };
                regs.insert(r0, v);
                let sf = src.full_register();
                if sf != r0 {
                    alias.insert(r0, alias.get(&sf).copied().unwrap_or(sf));
                }
                match bound.get(&sf).copied() {
                    Some(n) => bound.insert(r0, n),
                    None => bound.remove(&r0),
                };
            }
            Mnemonic::Movzx if r0 != Register::None && mem_simple && ins.memory_size().size() == 1 && ins.memory_index_scale() == 1 => {
                let idx = ins.memory_index().full_register();
                let byte_tab = addr_of(get(&regs, ins.memory_base()), ins.memory_displacement64());
                let idx_bound = bound.get(&idx).copied();
                regs.insert(r0, Sym::Unknown);
                bound.remove(&r0);
                if let (Some(n), Some(t)) = (idx_bound, byte_tab) {
                    if let Some(bytes) = pe.slice_from(resolve(t), n) {
                        if bytes.len() == n {
                            bound.insert(r0, *bytes.iter().max()? as usize + 1);
                        }
                    }
                }
            }
            Mnemonic::Mov | Mnemonic::Movsxd
                if r0 != Register::None && mem_simple && ins.memory_size().size() == 4 && ins.memory_index_scale() == 4 =>
            {
                let idx = ins.memory_index().full_register();
                let table = addr_of(get(&regs, ins.memory_base()), ins.memory_displacement64());
                let v = match (bound.get(&idx).copied(), table) {
                    (Some(n), Some(table)) => Sym::Entry { table, signed: m == Mnemonic::Movsxd, n },
                    _ => Sym::Unknown,
                };
                regs.insert(r0, v);
                bound.remove(&r0);
            }
            Mnemonic::Add if r0 != Register::None && ins.op1_kind() == OpKind::Register && ins.op1_register().is_gpr64() => {
                let (a, b) = (get(&regs, r0), get(&regs, ins.op1_register()));
                let base_of = |v: Sym| match v {
                    Sym::Const(c) => Some(Addr::Abs(c)),
                    Sym::Init(r) => Some(Addr::InitPlus(r, 0)),
                    _ => None,
                };
                let v = match (a, b) {
                    (Sym::Entry { table, signed, n }, other) | (other, Sym::Entry { table, signed, n }) => match base_of(other) {
                        Some(plus) => Sym::Target { table, signed, n, plus },
                        None => Sym::Unknown,
                    },
                    _ => Sym::Unknown,
                };
                regs.insert(r0, v);
                bound.remove(&r0);
            }
            _ => handled = false,
        }
        if !handled {
            // anything else: forget every register it may write
            for r in written {
                regs.insert(r, Sym::Unknown);
                bound.remove(&r);
            }
        }
    }
    None
}

/// Decode a bounded CFG starting at `entry` using `iced-x86`.
pub fn decode_function(pe: &MappedPe, entry: u64, stop_pc: u64) -> Result<DecodedFunction, String> {
    if !pe.contains_code(entry) {
        return Err(format!("entry 0x{entry:x} outside code range 0x{:x}..0x{:x}", pe.code_lo, pe.code_hi));
    }

    // Use `.pdata` range if available; otherwise a bounded 64 KiB leaf window.
    let (bound_lo, bound_hi) = if let Some((lo, hi)) = pe.pdata_range_for(entry) {
        (lo, hi.min(pe.code_hi))
    } else {
        (entry, entry.saturating_add(65536).min(pe.code_hi))
    };

    // Code in the other `.pdata` chunks of the same function is part of this function too:
    // without this, every jump or fallthrough between chunks left the compiled unit (tail
    // dispatch through the runtime, all guest registers flushed and reloaded).
    let root = pe.function_root(entry);
    let in_bounds = |va: u64| -> bool {
        (va >= bound_lo && va < bound_hi) || (root.is_some() && pe.function_root(va) == root)
    };

    // Scarlet Nexus has functions up to 352 KB of code (~90k instructions); 32k was not enough.
    const MAX_INSNS: usize = 262144;
    let mut instructions: BTreeMap<u64, Instruction> = BTreeMap::new();
    let mut block_starts: BTreeSet<u64> = BTreeSet::new();
    let mut queue: VecDeque<u64> = VecDeque::new();
    // next_ip -> pc of instructions that may fall through to next_ip (for find_jump_table)
    let mut fall_pred: HashMap<u64, u64> = HashMap::new();
    let mut jump_tables: HashMap<u64, Vec<u64>> = HashMap::new();
    let want_tables = crate::lower::jump_tables_enabled();

    block_starts.insert(entry);
    queue.push_back(entry);

    while let Some(mut pc) = queue.pop_front() {
        while !instructions.contains_key(&pc) {
            if !in_bounds(pc) {
                break;
            }
            if instructions.len() >= MAX_INSNS {
                return Err(format!("instruction budget exceeded at 0x{entry:x}"));
            }
            let Some(bytes) = pe.slice_from(pc, 15) else {
                break;
            };
            let mut dec = Decoder::with_ip(64, bytes, pc, DecoderOptions::NONE);
            let ins = dec.decode();
            if ins.is_invalid() || ins.len() == 0 {
                break;
            }
            let next_pc = ins.next_ip();
            instructions.insert(pc, ins);
            if !matches!(ins.flow_control(), FlowControl::UnconditionalBranch | FlowControl::Return | FlowControl::IndirectBranch) {
                fall_pred.insert(next_pc, pc);
            }

            // Cold-prefix checkpoint terminates this block explicitly.
            if stop_pc != 0 && pc == stop_pc {
                break;
            }

            match ins.flow_control() {
                FlowControl::Next => {
                    pc = next_pc;
                }
                FlowControl::UnconditionalBranch => {
                    if ins.op_count() == 1
                        && matches!(ins.op0_kind(), OpKind::NearBranch64 | OpKind::NearBranch32 | OpKind::NearBranch16)
                    {
                        let target = ins.near_branch_target();
                        if in_bounds(target) {
                            block_starts.insert(target);
                            if !instructions.contains_key(&target) {
                                queue.push_back(target);
                            }
                        }
                    }
                    break;
                }
                FlowControl::ConditionalBranch => {
                    let target = ins.near_branch_target();
                    if in_bounds(target) {
                        block_starts.insert(target);
                        if !instructions.contains_key(&target) {
                            queue.push_back(target);
                        }
                    }
                    if in_bounds(next_pc) {
                        block_starts.insert(next_pc);
                        if !instructions.contains_key(&next_pc) {
                            queue.push_back(next_pc);
                        }
                    }
                    break;
                }
                FlowControl::Call | FlowControl::IndirectCall => {
                    // Calls return to next_pc (unless the callee doesn't return; safe to decode fallthrough).
                    if in_bounds(next_pc) {
                        block_starts.insert(next_pc);
                        pc = next_pc;
                    } else {
                        break;
                    }
                }
                FlowControl::Interrupt => {
                    // Treat single mid-function `int3` (e.g. Unity DebugBreak) as fallthrough,
                    // while stopping at multi-byte `0xCC` inter-function padding.
                    if ins.mnemonic() == iced_x86::Mnemonic::Int3
                        && in_bounds(next_pc)
                        && pe.slice_from(next_pc, 1).map(|b| b[0] != 0xCC).unwrap_or(false)
                    {
                        pc = next_pc;
                    } else {
                        break;
                    }
                }
                FlowControl::IndirectBranch => {
                    if want_tables && ins.mnemonic() == Mnemonic::Jmp {
                        if let Some(targets) = find_jump_table(pe, &instructions, &fall_pred, pc, &in_bounds) {
                            for &t in &targets {
                                block_starts.insert(t);
                                if !instructions.contains_key(&t) {
                                    queue.push_back(t);
                                }
                            }
                            jump_tables.insert(pc, targets);
                        }
                    }
                    break;
                }
                FlowControl::Return | FlowControl::Exception => {
                    break;
                }
                FlowControl::XbeginXabortXend => {
                    pc = next_pc;
                }
            }
        }
    }

    if !instructions.contains_key(&entry) {
        return Err(format!("failed to decode entry instruction at 0x{entry:x}"));
    }

    Ok(DecodedFunction {
        entry,
        bound_lo,
        bound_hi,
        instructions,
        block_starts,
        jump_tables,
    })
}
