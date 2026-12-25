package io.yonuxos.ipc;

import android.view.Surface;

interface IX11EngineService {
    boolean startServer(String socketDir, int displayNum, int width, int height, int dpi, String gpuTier);
    void attachSurface(in Surface surface, int width, int height, float refreshRate);
    void detachSurface();
    void resizeDisplay(int width, int height, int dpi);
    void sendPointerEvent(int x, int y, int button, boolean down, boolean relative);
    void sendScrollEvent(float dx, float dy);
    void sendKeyEvent(int keyCode, boolean down);
    void syncClipboardFromAndroid(String text);
    String getStatusJson();
    int getProcessPid();
    void shutdownAndExit();
}
