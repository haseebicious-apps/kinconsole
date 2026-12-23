package io.github.haseebicious.kinconsole.agent;

import android.view.Surface;

interface IScreenCaptureService {
    void startMirror(in Surface surface, int maxWidth, int maxHeight, int dpi);
    void stopMirror();
    byte[] captureSingleFrame(int maxWidth, int quality);
    String getForegroundPackage();
    boolean grantOverlaySelf(String packageName);
    boolean injectKeyEvent(int keyCode);
    void destroy();
}
