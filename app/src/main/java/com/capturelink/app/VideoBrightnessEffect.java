package com.capturelink.app;

import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.RgbMatrix;

/** Video-only brightness (same as the RasVibe player). level: -1 .. 0 (original) .. +1. */
@UnstableApi
public final class VideoBrightnessEffect implements RgbMatrix {
    private volatile float level = 0f;

    public void setLevel(float value) { level = Math.max(-1f, Math.min(1f, value)); }
    public float getLevel() { return level; }

    @Override
    public float[] getMatrix(long presentationTimeUs, boolean useHdr) {
        float l = level;
        float scale;
        float offset;
        if (l < 0f) { scale = 1f + l * 0.85f; offset = 0f; }
        else { scale = 1f + l * 1.6f; offset = l * 0.10f; }
        return new float[] {
                scale, 0f, 0f, 0f,
                0f, scale, 0f, 0f,
                0f, 0f, scale, 0f,
                offset, offset, offset, 1f
        };
    }
}
