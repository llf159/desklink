package com.mingyuan.desklink;

import com.mingyuan.desklink.IClipboardCallback;

interface IDeskLinkShizukuService {
    void destroy() = 16777114;
    int getUid() = 1;
    int startWebDav(String rootPath) = 2;
    void stopWebDav() = 3;
    boolean grantAppPermissions(String packageName) = 4;
    String getClipboardText() = 5;
    boolean setClipboardText(String text) = 6;
    void setClipboardCallback(IClipboardCallback cb) = 7;
    boolean injectMouse(int kind, int mask, int x, int y) = 8;
    boolean injectKeyEvent(int action, int keyCode, int metaState) = 9;
    boolean injectText(String text) = 10;
    boolean setScreenPower(boolean on) = 11;
    int findAdbPort() = 12;
}
