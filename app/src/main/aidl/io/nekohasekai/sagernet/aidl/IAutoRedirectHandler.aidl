package io.nekohasekai.sagernet.aidl;

interface IAutoRedirectHandler {
    oneway void writeLog(int level, String message) = 1;
    ParcelFileDescriptor getJudgeFlow() = 2;
    ParcelFileDescriptor getRedirectListener() = 3;
    ParcelFileDescriptor getRouteAddressSet() = 4;
}
