package io.nekohasekai.sagernet.aidl;

import io.nekohasekai.sagernet.bg.scan.ScanRunState;

// IP scanner runs (ScanEngine), delivered in order: onSync first after registering, with every run's state; then onState
// on every change (progress at most every 250 ms) and onResults when a run's results changed (a saved scan's result
// list, a finder's hits).
oneway interface IScanCallback {
  void onSync(in List<ScanRunState> states);
  void onState(in ScanRunState state);
  void onResults(long id);
}
