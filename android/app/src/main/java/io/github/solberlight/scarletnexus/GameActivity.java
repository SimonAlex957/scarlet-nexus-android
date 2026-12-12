package io.github.solberlight.scarletnexus;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.RelativeLayout;

import org.libsdl.app.SDLActivity;

/**
 * Runs Scarlet Nexus via Clean-Room Cranelift Lazy JIT:
 * SDL3 hosts the Vulkan surface, input and audio; libmain.so hosts the Win64 runtime,
 * Cranelift ARM64 JIT, XAudio2.9 mixer, and Direct3D 11 via DXVK Native.
 */
public class GameActivity extends SDLActivity {
    /** Longest side of the render surface unless the player asked for full resolution. */
    static final int RENDER_MAX = 1280;

    @Override protected String[] getLibraries() {
        return new String[] { "SDL3", "main" };
    }

    @Override protected String[] getArguments() {
        // The third argument tells the runtime that this Steam account was confirmed to own the game
        // (SteamOwnership); without it the runtime will not start the Steam release.
        String owner = SteamOwnership.verified(this) ? "owner=" + SteamOwnership.APP_ID : "owner=0";
        return new String[] { Launcher.gameDir(this).getAbsolutePath(), Launcher.userDir(this).getAbsolutePath(), owner };
    }

    static native void nativeSetPad(int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    static native void nativeTap(float x, float y);
    static native void nativeLook(float dx, float dy);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (mSurface == null) return;
        if (mLayout != null)
            mLayout.addView(new PadView(this), new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        SharedPreferences prefs = getSharedPreferences(Launcher.PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(Launcher.PREF_FULL_RES, false)) return;
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int w = Math.max(dm.widthPixels, dm.heightPixels), h = Math.min(dm.widthPixels, dm.heightPixels);
        if (w <= RENDER_MAX) return;
        int sw = RENDER_MAX, sh = Math.round((float) h * RENDER_MAX / w / 16f) * 16;
        Log.i("ScarletNexusPort", "render surface " + sw + "x" + sh + " (display " + w + "x" + h + ")");
        mSurface.setLayoutParams(new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mSurface.getHolder().setFixedSize(sw, sh);
        nativeSetenv("W64_RENDER_SIZE", sw + "x" + sh);
    }
}
