package io.yonuxos.ipc;

interface IShell2000Service {
    int getUid();
    String execCommand(String command);
    String applyPhantomProcessFix();
    void shutdown();
}
