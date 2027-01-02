package com.user.agent;

interface IShellService {
    // AIDL needs an id on every method or on none. Shizuku reserves 16777114 for destroy.
    void destroy() = 16777114;
    String exec(String command) = 1;
}
