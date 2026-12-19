package io.nekohasekai.sagernet.aidl;

interface IAutoRedirectSession {
    void close() = 1;
    void updateRouteAddressSet() = 2;
}
