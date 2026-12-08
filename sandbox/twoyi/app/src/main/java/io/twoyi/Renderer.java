/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.view.MotionEvent;
import android.view.Surface;

/**
 * Native bridge for the Twoyi-compatible renderer and guest init launcher.
 * The JNI class name deliberately stays io.twoyi.Renderer; only the
 * applicationId differs from upstream.
 */
public final class Renderer {

    static {
        System.loadLibrary("twoyi");
    }

    private Renderer() {
    }

    public static native void init(
            Surface surface,
            String loader,
            String rootfs,
            String logPath,
            int width,
            int height,
            float xdpi,
            float ydpi,
            int fps);

    public static native void resetWindow(
            Surface surface, int top, int left, int width, int height, int fbWidth, int fbHeight);

    public static native void removeWindow(Surface surface);

    public static native void handleTouch(MotionEvent event);

    public static native void sendKeycode(int keycode);

    public static native void stop();

    public static native boolean isRunning();
}
