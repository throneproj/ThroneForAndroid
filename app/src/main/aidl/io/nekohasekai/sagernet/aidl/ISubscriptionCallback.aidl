package io.nekohasekai.sagernet.aidl;

// state: 0 idle, 1 queued, 2 running.
oneway interface ISubscriptionCallback {
  void onState(long gid, int state);
  // A box for the user; actions: ReportAction.toJson, its buttons ("" for none).
  void onReport(long gid, String title, String text, String actions);
  void onError(long gid, String message);
  // The running config is out of date: a profile or the routing it was built from has changed.
  void onReloadNeeded();
}
