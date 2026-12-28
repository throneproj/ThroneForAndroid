package io.nekohasekai.sagernet.aidl;

import io.nekohasekai.sagernet.aidl.IChainStepCallback;
import io.nekohasekai.sagernet.aidl.IScanCallback;
import io.nekohasekai.sagernet.aidl.ISubscriptionCallback;
import io.nekohasekai.sagernet.aidl.ITestSessionCallback;
import io.nekohasekai.sagernet.bg.scan.ScanRunState;
import io.nekohasekai.sagernet.bg.test.TestSpec;

interface ICoreService {
  // Test sessions: returns the session id, -1 while another session runs; stopTests stops the running one.
  int startTest(in TestSpec spec, ITestSessionCallback cb);
  void stopTests();

  // Whether a profile is connected (see ktx serviceConnected).
  boolean serviceConnected();

  // Chain editor hop test: URL-tests the unsaved hops (top first) of a chain in group gid, storing nothing; false while
  // a test session runs, else cb gets one onDone. stopChainStepTest stops it and leaves a session alone.
  boolean startChainStepTest(in long[] hops, long gid, IChainStepCallback cb);
  void stopChainStepTest();

  // Subscriptions (desktop GroupUpdater queue).
  void refreshGroup(long gid, boolean first);
  void refreshAll();
  long subscribeUrl(String url, String name, boolean autoUpdate);
  // Both block until the import is done and return {title, text, actions} as ISubscriptionCallback.onReport has them;
  // without a title the text is a status line.
  String[] importUrl(String url, long gid);
  // One import of every file in paths; fileNames[i]: base name of the user's file paths[i] came from, "" for other text.
  String[] importFiles(in String[] paths, long gid, in String[] fileNames);
  String groupAction(long gid, String action);
  String resolveProfiles(in long[] ids);
  void registerSubscriptionCallback(ISubscriptionCallback cb);
  void unregisterSubscriptionCallback(ISubscriptionCallback cb);

  // WARP: blocks up to 10 s + 10 s per API host; returns JSON (see WarpRegistration). The core ignores the TLS
  // fragment options with a proxy; tlsFragmentMethod "" = off, tlsFragmentFallbackDelay is a Go duration, "" = 500ms.
  String warpRegister(String tunnelType, String proxy, in String[] apiHosts, String tlsFragmentMethod,
      String tlsFragmentFallbackDelay);

  // AmneziaWG I1..I5 from a QUIC handshake to domain, built offline; returns JSON (see QuicSignature).
  String genQuicSignature(String domain);

  // Performance profile of :bg: blocks for the window (at most 60 s) or until stopDiagnostics, attaches each file of
  // attachmentPaths by its name and writes the zip to outputPath; returns "" or the error (see CoreDiagnostics).
  String captureDiagnostics(int durationMs, boolean contention, boolean trace, in String[] attachmentPaths, String outputPath);
  void stopDiagnostics();

  // Rule tester: walks the running instance's route rules, or a routing profile's config started stripped; blocks up
  // to 30 s plus the build. Request and reply are JSON (see RouteTester).
  String testRoute(String requestJson);

  // Service check: the categories and checks of the definitions a check would run with, downloading a newer copy when
  // due; returns the ParseServiceChecks description JSON, "" when the core cannot describe them (see ServiceDefinitions).
  String describeServiceChecks();

  // IP scanner (desktop ScanManager, see ScanEngine). Saved resolver scans run under their id, WARP finder runs under
  // ids from -1 down. startScan blocks for the checks and returns {"error","targetsChanged"}; mode is StartMode.code.
  String startScan(long scanId, int mode);
  // The stored profile profileId, or with draftType set an editor's unsaved outbound (draftJson) in group gid;
  // nodeFilter is the node filter's text (see NodeFilter). Returns {"id","error"}, id < 0 on success.
  String startWarpFinder(long profileId, String draftType, String draftJson, long gid, long handshakeVia, String nodeFilter);
  // A running finder's node filter, from its next check on.
  void setWarpFinderNodeFilter(long id, String nodeFilter);
  // Pauses a saved scan or stops a finder run; the run reports through onState when it has stopped.
  void pauseScan(long id);
  void forgetWarpFinder(long id);
  // The state of one run, null when unknown, and of every run.
  ScanRunState scanState(long id);
  List<ScanRunState> activeScans();
  // A registered callback first gets the state of every run.
  void registerScanCallback(IScanCallback cb);
  void unregisterScanCallback(IScanCallback cb);
}
