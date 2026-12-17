package com.example.data.local;

interface IGinxShizukuService {
    void destroy();
    String testAndroidData();
    String scanFolder(String absolutePath);
    byte[] readFile(String absolutePath);
    String writeFile(String absolutePath, in byte[] bytes);
}
