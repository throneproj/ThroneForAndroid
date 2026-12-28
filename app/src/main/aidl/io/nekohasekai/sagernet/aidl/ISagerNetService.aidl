package io.nekohasekai.sagernet.aidl;

import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback;
import io.nekohasekai.sagernet.aidl.LiveStatsBatch;
import io.nekohasekai.sagernet.bg.VpnAuthState;
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorReport;
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus;

interface ISagerNetService {
  int getState();
  String getProfileName();
  // The network that paused the service (bg.NetworkActions), as shown; "" when none did. The state is Stopped then.
  String getPausedOn();

  void registerCallback(in ISagerNetServiceCallback cb, int id);
  oneway void unregisterCallback(in ISagerNetServiceCallback cb);
  oneway void resetTraffic(in long[] profileIds);

  // The running instance's URL test in ms, or -2 when it failed through an OpenVPN/OpenConnect exit whose tunnel is up.
  int urlTest();

  // Refreshes the running instance's remote rule-sets; blocks up to about 60 s. Returns {"updated":n,"error":"text"}.
  String updateRuleSets();

  // The running auto-selectors; one of them with its member table, which cbAutoSelectorUpdate never carries, null when
  // it does not run; re-probe its members; pin a member profile (-1 = automatic). Both actions return at once and report
  // through cbAutoSelectorUpdate.
  AutoSelectorReport autoSelectors();
  AutoSelectorStatus autoSelectorStatus(String groupTag);
  void autoSelectorRecheck(String groupTag);
  void autoSelectorSelect(String groupTag, long memberProfileId);

  // The live graphs' points after afterSerial of session (bg.LiveStatsRecorder); another session returns them all.
  LiveStatsBatch liveStats(long session, long afterSerial);

  // Sign-in of the running instance's VPN endpoints (bg.VpnAuthRuntime): its pending challenges and refused
  // sign-ins, also pushed through cbVpnAuthUpdate. Submit and cancel return "" or the core's error; answerJson is
  // {"username","password","secret","form_values":{submission_key: value}} and is never logged.
  VpnAuthState vpnAuthState();
  String submitVpnChallenge(String tag, String id, String answerJson);
  String cancelVpnChallenge(String tag, String id);
}
