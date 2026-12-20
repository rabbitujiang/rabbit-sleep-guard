package com.rabbit.sleepguard;

import android.os.ParcelFileDescriptor;

interface IShellService {
    void destroy() = 16777114;
    String run(String command) = 1;
    ParcelFileDescriptor screenshot() = 2;
}
