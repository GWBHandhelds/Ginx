package com.example.data.local;

import com.example.data.local.IGinxShizukuListener;

interface IGinxShizukuService {
    void destroy();
    String testAndroidData();
    String scanFolder(String absolutePath);
    byte[] readFile(String absolutePath);
    String writeFile(String absolutePath, in byte[] bytes);
    void startWatchingFolder(String absolutePath, IGinxShizukuListener listener);
    void stopWatchingFolder(String absolutePath);
    void stopWatchingAllFolders();
}
