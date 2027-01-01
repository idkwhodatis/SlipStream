# Slipstream Android behaviour checklist

Checked items link to automated coverage. Open items are hands-on checks. Use a parked
bike for switchgear and device checks. Record the phone, Android version, device
and result when checking a release. Change the expectation here when a decision changes.

Run `just slipstream-unit-test` for the JVM checks and `API=33 just slipstream-emulator-test`
for both emulator suites. Use 33, 34, 35, 36 or 37.2. GitHub runs the JVM suite once and
both emulator suites on Android 13–17 before building a release. The emulator tests use
a disposable Google APIs image and reinstall Slipstream.

## AutoKit diagnostics

- [x] Slow AA version replies keep the socket open while the phone is locked. After 30
  seconds of unanswered requests with the phone awake and unlocked, retry the socket
  once. Keep waiting on the next connection until a reply or disconnect. [AaProjectionTest]
- [ ] **Phone** In Android Auto mode, check that Slipstream does not launch the
  remote over the phone's AA setup activity. An already open remote must switch
  to its connected view. Otherwise tap the notification to bring it forward.
  Standalone Slipstream mode should still open the remote automatically.
- [ ] **Phone** With the head unit server running, connect while locked, then unlock
  and complete any AA prompt. Check that the server stays up, that an absent server
  is shown separately and that starting it resumes connection without toggling CarPlay.

- [x] A rotary controller with X/Y tilt enables hybrid mode by default. With Direct,
  a swipe up or left produces one counterclockwise step, down or right one clockwise
  step. Tilting the knob still sends an arrow key. [AaControlsTest]
- [x] Media session position tracks playback speed, respects pauses and stays within
  the duration when known. [VehicleNowPlayingTest]
- [x] Position ticks reuse callback-invalidated metadata snapshots. Repeated cover
  pixels reuse the encoded JPEG; track/session changes reject late cover results,
  transient same-track missing artwork retains the previous cover, and a failed
  encode gets one retry. A fixed 30 s reconciliation refreshes session lists and metadata
  even while idle, checks missed callbacks and retries callback registration. Active playback
  ticks still run every 5 s; a transient missing/failed read gets one 1 s retry.
  [VehicleNowPlayingTest]
- [ ] **Vehicle** On a subscribed AutoKit connection, play, pause, seek, switch apps
  and skip to a different track. Check the device's title, artist, album, player and
  progress. Verify stale fields clear on stop. The launcher media listener needs
  notification access. Verify audio continues without it.
- [ ] **Vehicle** Reconnect an AutoKit that advertises reception of iAP2 0x5001 but
  omits StartNowPlayingUpdates on the AirPlay tunnel. With notification access,
  confirm a compatibility snapshot after 3 seconds and the native dashboard
  updates on track changes. An explicit subscription replaces the compatibility
  mask, and StopNowPlayingUpdates suppresses subsequent updates on that link.
  Non-AutoKit and accessories without the advertised capability must not use the
  compatibility path.
- [ ] **Vehicle** With embedded MediaSession artwork, verify the native dashboard
  renders a bounded JPEG from the negotiated iAP2 FileTransfer session. Skip
  between different covers, then a track without artwork; verify no old cover
  persists. Metadata and audio must continue if the accessory rejects a cover.
- [ ] **Vehicle** Test the left steering-wheel pad's previous/next swipes. A
  consumer-array Music Control HID report should send media key press/release
  pairs without changing the knob or console-pad navigation.
- [ ] **Vehicle** Compare Rotary only and Touch + arrows on the split dashboard.
  Check rotary detents, nudges, select and Back separately. Android Auto owns
  the focus groups; log actual transmitted relative/key events to identify
  whether a failure is inside Android Auto or the bridge.
- [ ] **Vehicle** Compare Rotary only against Rotary + pad (test) at identical
  resolution and DPI. The latter adds only the actually detected navigation
  pad announcement without altering the selected input mapping. Confirm knob
  rotation can focus an entire Coolwalk card and selecting it maximizes that
  card; presence of a touchpad announcement alone does not pass this check.
- [ ] **Vehicle** Select Mercedes COMAND (AutoKit) in the device's Switchgear
  mapping with Android Auto controls set to Auto. Check it announces the Car vehicle class,
  native rotary and directional keys without a UI-navigation touchpad. Check the whole-card
  focus and press to maximize, media, Gemini vehicle microphone, and reconnect. The generic
  dongle must not select Mercedes automatically, and an explicit AA controls setting must
  override the preferred input mode. Mercedes pad swipes produce distinct up, down, left
  and right key edges; the dial retains rotary detents. Direct retains its existing vehicle
  class and swipe-to-detent behavior. [AaControlsTest]
- [ ] **Vehicle** While parked, test each direction of the steering and console pads, both Back
  buttons, tilt, press and rotation. Check focus between the main panel, second panel and taskbar.
  Try Rotary only and Touch + arrows. Android Auto chooses the final taskbar position.
  For a missing input compare the HID navigation and AA input binding lines in a private log bundle.

- [x] Android Auto receives the vehicle night mode on subscription and on changes.
  Without a vehicle reading it follows the phone configuration. [AaNightTest]
- [x] Choosing Shizuku preserves the built-in pairing and prevents automatic ADB startup.
  A missing service leaves setup blocked. [ShizukuAccessTest]
- [ ] **Phone** Start Shizuku in ADB mode and grant access from General. Check the service
  across a Wi-Fi change, a permission denial, a restart and a switch back to built-in ADB.
- [ ] **Vehicle** While parked, toggle the lights, reconnect and check the NIGHT events.
  For a disconnect record elapsed time, Wi-Fi state and any RTSP or keep-alive errors.

- [x] This separate package offers no stock updates or upstream crash reporting. The update
  checks below describe the stock package. [UpdatesInstallTest]
- [ ] **Phone** Check the diagnostic build label, then open Report an issue. Share ZIP opens
  a chooser with no preset email address. Review the raw SETUP log before sharing.
- [x] Changing the saved resolution reopens Android Auto only if the selected frame changes.
  A cancelled connection attempt cannot publish to its replacement. [AaProjectionTest]
- [x] An open Display screen tracks the device viewport through inset changes and reconnects.
  Invalid saved dimensions are treated as unknown. [AaResolutionPrefsTest]
- [ ] **Phone** Check decoder output dimensions against the requested frame, then switch to 720p
  and disconnect during the switch. On reconnect, check the saved choice and touch positions.

## Setup and reconnect

- [x] A fresh install distinguishes Developer options off, wireless debugging off and a missing
  pairing. Android 17 hides the developer setting. Only the applicable server issue appears.
  [SetupTest]
- [x] Allow requests the required permissions. Android 14+ can grant limited photo access; the
  warning stays until photo access is usable. Without it, home falls back to the built-in wallpaper.
  A connected server grants permissions without a dialog. [SetupTest], [ServerTest]
- [x] Pair opens Developer options and the pairing dialog. Slipstream pairs with Android, starts
  the server and connects again after stopping both processes. [WirelessPairingTest]
- [x] A failed code allows another attempt. A second code during pairing is ignored. The manual
  path offers notification input. [PairingTest]
- [x] An update keeps the server. Clearing data or reinstalling refuses the previous server.
  [ServerTest]
- [x] Slipstream listens for devices with full or selected photo access, and again after an update
  without being opened. [ListeningServiceTest], [ListeningTest]
- [x] Home, the notification and the tile only say Ready to connect while both Bluetooth services
  are up. Until then they say it's starting, or list the setup issue in the way.
  [HomeStateTest], [NoticeTest]
- [x] Setup is checked as Bluetooth, permissions, developer settings, the network, the server or
  Android Auto change. With nothing to set up there are no other checks; a fix Android doesn't
  announce is looked for every few seconds while it's needed. [SetupWatchTest], [SetupIssueTest]
- [x] Failing to start, stopping by itself or failing to register with Bluetooth for 10 s is an
  error, not a setup issue: a card on home with the reason, Retry and Report issue, an alerting
  notification, and Error on the tile. A failed connection uses the same card. [ListeningTest],
  [ErrorCardTest], [HomeStateTest]
- [x] Where Android denies Slipstream's service INJECT_EVENTS, or refuses a touch or key, home warns
  that touch and buttons are blocked and still says Ready to connect. [HomeStateTest]
- [x] The server grants Slipstream secure settings, to keep USB debugging and wireless debugging on.
  Where the phone refuses, setup warns that the service can't be kept running, home still says Ready
  to connect, and the grant is tried again until it takes. [ServerTest], [SettingsGrantTest], [HomeStateTest]
- [ ] **Realme, OPPO or OnePlus phone** That warning shows with Disable permission monitoring off, and
  goes within a minute of turning it on.
- [ ] **HyperOS phone** The warning shows with USB debugging (Security settings) off, and goes once
  it's on.
- [ ] **Phone** On a fresh install check the accessibility consent flow and manual notification
  reply separately. Enter a wrong code, then a fresh valid one. Reboot, reconnect to Wi-Fi
  and verify the service comes back without another pairing.

The automatic pairing scenario grants notification and secure settings permissions so the app
can enable its reader. Android supplies the pairing dialog and performs the pairing. The runner
opens the classic ADB port before instrumentation because restarting adbd interrupts the test.
The process restart check does not exercise a phone reboot.

## D-pad and focus on home

- [x] Arrows move to the nearest target in the direction pressed, preferring targets in line.
  Next and Previous step through panes, then along the navbar. [HomeNavigationTest]
- [x] The first arrow highlights the first target. Moving from a pane to the navbar lands on
  the first taskbar entry, or Apps if empty. [HomeNavigationTest], [HomeKeysTest]
- [x] Select or a touch enters a pane. Touching the navbar or the gap leaves the entered
  pane unchanged. [HomeKeysTest]
- [x] An entered app receives keys. Other docked apps cannot take them. Entering a widget
  routes keys to home. [DockingTest], [HomeNavigationTest], [HomeKeysTest]
- [x] Home leaves an entered pane. Back leaves a widget, goes to an entered app, or clears
  the highlight when nothing is entered. [HomeKeysTest], [HomeNavigationTest]
- [x] A Back that reaches home leaves it open. [HomeKeysTest]
- [x] A fullscreen app or open drawer gets the d-pad and clears the highlight.
  [HomeNavigationTest]
- [x] Highlighting leaves the neighbour unchanged. Entering keeps focus and dims the other pane.
  Covering home suppresses both effects. [HomeLayoutTest]
- [ ] **Device** Enter a widget and move to each boundary. Focus must stay inside it.
  Check the highlighted outline and light wash, the outline without wash after entry, dimmed
  neighbours, faded navbar and circular taskbar focus rings.

## Long-press middle

- [x] Holding the middle for about 0.6 s focuses Home, or Apps when already home. A tap sends
  Select on release. Arrows pass through as held for repeat. [PressesTest], [HomeKeysTest]
- [x] Left goes to Back, right along the taskbar and up into the panes on home.
  [HomeNavigationTest], [HomeKeysTest]
- [x] Select acts on the focused button. Back, another hold or 8 s idle restore the prior
  focus, including an entered pane. [HomeNavigationTest], [HomeKeysTest]
- [x] Apps can close the open drawer. Releases follow the destination of their presses.
  [HomeNavigationTest], [HomeKeysTest]
- [x] Focusing the navbar holds it open over an immersive app. [NavbarLookTest]
- [ ] **Switchgear** Repeat the tap, hold, arrow repeat and release checks on the bike while
  switching between an app, a widget and the drawer. Check that no key stays down.

## Taskbar, navbar and status bar

- [x] Favourites come first in slot order. Open favourites appear once. New apps join the end,
  existing entries keep their places and the least recent drop off at capacity. [TaskbarTest]
- [x] An entry identifies the app to open. Selecting a docked app makes it fullscreen.
  An existing task is raised. A launch less than 5 s old is left to start. [TaskbarTest],
  [DockingTest], [DockTest]
- [x] The drawer opens and closes over the current app. The launcher stays out of the list of
  recent apps used by the taskbar. [DockTest]
- [x] Home becomes Apps on home. Apps again or Home closes the drawer. [HomeKeysTest]
- [x] Auto places the bar at the bottom in portrait and left in landscape. Bottom, Left,
  Right and Top stay fixed. Turning the bar off removes its strip. [HomeLayoutTest]
- [x] Home uses the dock appearance. A fullscreen app uses the flat bar. A vertical or
  immersive flat bar is solid. [NavbarLookTest]
- [x] The status bar spans the top, above the navbar on any edge and above apps. Each bar has
  its size. [HomeLayoutTest], [DockTest]
- [x] Only one bar shows a module, spacers aside. Turning a bar off frees its modules. Turning
  the status bar back on drops the ones the navbar has. [BarModulesTest]
- [ ] **Device** Check the status bar's black corners meet the screen's edges, and its text
  reads at a glance.
- [ ] **Device** Open a favourite by touch, switch tasks and check the blue ring follows the
  top app. Return home without restarting home. With the navbar off, verify the taskbar is absent.
- [ ] **Device** Check that a horizontal bar floats over a non-immersive app and a side bar
  sits beside it. Check solid bars span the full edge.

## Immersive

- [x] An immersive fullscreen app collapses the unfocused, unrevealed bar. [NavbarLookTest]
- [x] The status bar hides with the navbar and leaves no grip. A swipe from the navbar's grip or
  down from the top shows both. [NavbarTouchTest]
- [x] On each edge, a swipe may start up to 32 dp inward of the grip and must travel 40 dp
  inward. Short, outward and sideways motion fail. The reveal lasts 5 s from the last use.
  [HomeLayoutTest]
- [ ] **Device** Tap the centred grip and swipe from each edge. The bar must overlay the app
  without resizing it.

## Home layout and docks

- [x] The split steps through 0, ¼, ⅓, ½, ⅔, ¾ and 1. Auto follows the long axis.
  Horizontal and Vertical override it. A single app tile fills the display. [HomeLayoutTest]
- [x] A docked app opens in its pane and returns there after Back even if Android keeps
  its task hidden, but not over an app opened meanwhile. [DockingTest], [DockTest], [NavbarTouchTest]
- [x] A task the docked app opens fullscreen goes in its pane too. [DockTest]
- [x] The launcher is excluded from the phone's recents. [HomeLayoutTest]
- [ ] **Phone and device** Check Auto uses the last connected device's orientation. Start a
  session with an app in front on the phone. It must stay there. Check recents after disconnect.

## Phone remote

- [x] Rows hold at most two modules. Navigation and favourites each occupy a separate row.
  Spare height is shared around and between rows. [PhoneRemoteTest]
- [x] The grid rejects overlap. Switching from d-pad to controller buttons allocates distinct
  mappings or refuses the change when full. Text, icons and colours survive saving.
  [PhoneRemoteTest]
- [x] Apps opens the phone drawer. Favourites use only the rows needed and page when full.
  Disconnect in the app bar asks first and Cancel keeps the session. [RemoteScreenTest],
  [PhoneRemoteTest]
- [x] Dimming and automatic brightness default on. After 10 s untouched, the idle setting is
  33% of active brightness by default. Touch restores brightness and restarts the timer.
  [PhoneRemoteTest], [RemoteDimTest]
- [x] Unconnected home stays awake for 2 minutes after the last touch. A live session keeps
  it awake. [PhoneRemoteTest]
- [x] Loading, failure and a loaded value are distinct. A pending setup check shows as loading.
  Stale results cannot overwrite a newer request. [HomeStateTest], [LoadableTest], [RefreshedTest]
- [x] A keyboard still up from the app before doesn't move or squeeze the remote. [RemoteScreenTest]
- [x] The remote and a preview follow which app is on the device's display. [TopAppTest]
- [x] Updates report download progress, ignore duplicate requests and return to idle after
  failure or installation. [UpdatesInstallTest]
- [x] Updates lists every version the channel offers, newest first: Stable the stable ones, Beta the
  betas too, Dev everything. Each dev build is listed once. Only a newer build is offered as an
  update. [UpdatesListTest]
- [x] Updates checks every channel when opened, and again from its action bar.
  [VersionsScreenTest]
- [x] Installing shows the download's progress in place of the button, for that version only.
  [VersionsScreenTest]
- [x] A version's page shows its changes, and Install unless it's the installed one. A failed check
  says so. [VersionsScreenTest]
- [x] Any build from 200 on can be installed over any other, keeping settings. Older ones offer a
  download, as Android refuses them until Slipstream is uninstalled. [UpdatesListTest],
  [OlderBuildTest], [VersionsScreenTest]
- [ ] **Phone** Open an older version from Updates, read its changes and install it, with and without
  Slipstream's service running. It reopens as that build with settings kept, and offers the newer one.
- [ ] **Phone and device** Check system navigation stops growing at its maximum size and
  Home becomes Apps when home is shown. Check a round d-pad and a cross in button mode.
  Verify each mapped key produces one down and up on the virtual keyboard, including cancellation.
  Check Apps is first with several favourites and confirm Disconnect ends the session.
- [ ] **Phone** Delay updates, weather and drawer loading. Each shows progress until the result
  arrives. Check automatic dimming and touch recovery under changing ambient light.

## Devices and streaming

- [x] The waiting card offers every nearby disabled or unpaired device. Disabled devices have
  distinct notification identities and connect actions. [NearbyDevicesTest], [DeviceNoticeTest]
- [x] Slipstream scans only while its screen is open. [ListeningServiceTest]
- [x] A scan only asks for services of nearby devices that could be a CarPlay device, by class and
  name. Phones, computers, toys and nameless unclassified devices are left alone. [ServiceProbeTest]
- [x] An enabled device is Slipstream's; others are left to Android Auto. While an enabled device
  takes Android Auto, or lists too little to tell, Android Auto can't use Bluetooth while Slipstream
  listens in Slipstream mode, as it takes a device the moment it links. That holds after Android
  resets its permissions, and ends as soon as Slipstream is disabled, or a minute after it dies or is
  uninstalled. With no such device Android Auto isn't touched. [TurnTest], [BlockAndroidAutoTest]
- [x] Supports Android Auto, on each device's page, shows what was detected, or that nothing has been
  yet. Setting it replaces that, and detection never changes it back. Off, an enabled device doesn't
  need the block, and a disabled one isn't left to Android Auto. [DeviceAndroidAutoTest], [TurnTest]
- [x] A device is unset until the user enables or disables it: its switch shows off, CarPlay stays
  up for it and enabling it is offered. [DeviceAndroidAutoTest], [TurnTest]
- [x] It's another device's turn once one links that isn't enabled and takes Android Auto, or that the
  user disabled and may. An enabled device or one being paired comes first, a session isn't interrupted, and
  an intercom changes nothing. [TurnTest]
- [ ] **Left to Android Auto** With a device enabled, link a disabled one that takes Android Auto. The
  block lifts, Android Auto restarts and projects to it within about 20 s, and home says so. With Android
  Auto running over USB, it isn't restarted. The block returns a minute after the device has gone.
- [ ] **Use Slipstream** On a device left to Android Auto, it enables the device, ends Android Auto's
  session and connects. A device without CarPlay doesn't offer it.
- [ ] **Device that doesn't come back** Reset to connect it, a device that hasn't linked again in 15 s
  is dialled once. Home is back to Ready to connect 15 s after that.
- [ ] **Device without Bluetooth audio** Android has nothing to reconnect it by, so after a reset it's
  dialled 2 s after its link drops, unless it has linked again. [ReconnectsTest]
- [x] Slipstream withdraws its CarPlay records while a device is left to Android Auto. It stays
  left to it until its hold expires. Projection renews the hold and the stored hold survives an app
  restart. [TurnTest], [HoldTest], [HoldStoreTest]
- [x] Where Android denies the shell MANAGE_APP_OPS_MODES, Android Auto is disabled as an app instead,
  so it doesn't work over USB either until unblocked. Home asks first, and General in Settings has the
  choice from then on. Android Auto that someone else disabled stays disabled. [AndroidAutoBlockTest],
  [ShellBlockTest]
- [x] Where Android refuses both, home warns that wireless Android Auto can't be blocked, while an
  enabled device may take it, and still says Ready to connect. [AndroidAutoBlockTest], [HomeStateTest]
- [ ] **ColorOS phone** With permission monitoring on, home asks to disable Android Auto, or the
  warning shows. With Disable permission monitoring on, only its Bluetooth is blocked.
- [ ] **Android Auto unblocked** Android Auto can use Bluetooth again once the profile is in Android
  Auto mode.
- [x] An iAP channel only starts a session once the device speaks on it, whoever opened it.
  [IapChannelTest]
- [ ] **Device that dials in** It has 4 s from linking before Slipstream dials it, or 8 s after
  Slipstream reset the link.
- [ ] **Device that dials in as Slipstream dials it** The session uses the channel the device speaks on
  first, and the other stays open until the session ends.
- [ ] **Device that calls RFCOMM channel 1** Android refuses its call, and it takes ours before it
  hangs up, connecting on its first link.
- [x] Session notices offer Disconnect. Failures offer retry and stop. [NoticeTest]
- [ ] **Device that can't sign** A device that answers the authentication challenge with an empty
  signature still connects if it sends its Wi-Fi details. After 10 s without them, or if it drops
  the link, the failed authentication error shows and it isn't reconnected until Retry.
- [x] The device is told the phone's real Bluetooth address, from the Bluetooth service, the
  settings or the last one read, whichever has it. A placeholder counts as not having it.
  [PhoneAddressTest]
- [ ] **Real device** Once streaming, the device is asked to drop the phone's Bluetooth, and the
  session carries on over Wi-Fi without it. After the session it reconnects as before.
- [ ] Without a real address, a failed authentication says the address couldn't be read.
- [x] The device is told the phone's real Wi-Fi address on its network, from the first source that
  has it, the last being the one it had there before. A placeholder counts as not having it.
  [MacLookupTest], [SavedWifiTest], [AccessoryWifiTest]
- [ ] Without a real Wi-Fi address the device is told the placeholder, which some accept. If it doesn't
  stream, the error says the address couldn't be read.
- [x] The phone's Wi-Fi switches over to the device's. Where Android won't let the shell do that, as
  on 13 and 14, Slipstream joins alongside the phone's network and Android asks to approve it.
  [PrimaryJoinTest], [AccessoryWifiTest]
- [x] A device's Wi-Fi details are saved once the phone has switched over to it, out of backups, logs
  and reports. Disabling the device or failing to join forgets them. [SavedWifiTest]
- [x] The phone switches to a device's saved Wi-Fi as soon as Bluetooth links, and the session carries
  on with that if the device sends the same details. If they differ, it joins what the device sent.
  It never turns Wi-Fi on for this, nor asks to approve it. [AccessoryWifiTest]
- [x] Each Bluetooth link joins the saved Wi-Fi afresh, and a session still waiting on it gets the full
  30 s. [AccessoryWifiTest]
- [ ] **Bike switched off** Slipstream doesn't link to it again as it shuts down, and the phone stays on
  its Wi-Fi. A device that ends the stream with Bluetooth already down gets 12 s to go or link by
  itself. Recovery after streaming uses the bounded waits below.
- [ ] **Bike switched off and straight back on** The stream starts on the first try.
- [ ] **Link without a session** If no session starts within 20 s of linking, or 6 s of unlinking, the
  phone goes back to its Wi-Fi, and that device isn't joined early again until it has streamed.
- [ ] **Bluetooth beside the early join** The device dials in, or takes our dial, no later than without
  saved details.
- [ ] **Android 13 or 14 phone and device** The approval shows on the first connection only, and
  video holds up with both networks connected.
- [x] All relay submissions use one monotonic presentation clock with strict microsecond
  ordering, including still redraws and sync requests. [RelayTimestampsTest]
- [ ] **Emulator** Verify idle and explicit redraw presentation timestamps on the actual
  relay, and that it leaves a caller-owned output Surface alive. [RelayTest]
- [ ] **Parked, encoder lifetime** Leave the screen still, request a fresh keyframe, then
  reconnect repeatedly. Still-screen frames must continue, there must be no backward
  timestamp drops, and the encoder input Surface must be released on normal and failed
  setup. Preview output surfaces remain owned by their callers.
- [x] Encoder shutdown returns queued output indices while forwarding is stopped. A bounded
  EGL request/retirement grace period disconnects a stalled consumer without releasing the
  EGL-owned Surface early; the encoder lease prevents replacement until the prior pipeline
  has retired. A timed-out display close during reopen must retire before opening a replacement;
  display previews are unavailable until the old pipeline has retired. Actual vendor-driver stalls still
  require device validation. [EncoderTeardownTest]
- [x] Available emulator encoders produce frames and exercise format fallback. [EncoderTest]
- [x] From Android 14, apps on the device's display keep drawing with the phone asleep, its
  always-on display included. [FrameRateTest]
- [x] An app that won't take its bounds is asked 8 times in a row, then every 5 s. [AttemptsTest]
- [x] Every 5 s a session logs frame rates, touches lost or slow, task resizes, heat and free
  memory, to Sentry too where reports are on. [StreamStatsTest], [ServerStatsTest]
- [x] Local video stage summaries report average/maximum wall-clock milliseconds and
  count for texture acquisition, GL submission, EGL swap, exact-PTS submission to
  encoder callback and callback work including JNI. Unmatched PTS and EGL failures
  are counted; bounded timestamp-only history spans report windows. App CPU core
  percentage uses process CPU time (100 = one occupied core), not device-wide or
  VPU load. Decoder input dequeue times, submission/drop counts, codec hardware/software
  flags, thermal status and free memory are reported without changing quality.
  These are local timings, not GPU execution or vehicle presentation measurements.
  [VideoStageStatsTest]
- [ ] **Parked, long connection** Compare video stage statistics, CPU and thermal
  status as the phone warms; check whether display and encoder frame rates remain
  stable before adjusting resolution, FPS or bitrate.
- [x] Android Auto resolution defaults to Auto per device. The user can select 720p or 1080p
  under Display. [AaResolutionPrefsTest]
- [x] Auto fits the usable viewport with the smallest 720p or 1080p frame that covers both
  dimensions, capped at 1080p. A 1920 × 720 viewport uses 360 pixels of vertical margins
  in a 1920 × 1080 frame. Input is relative to the visible picture. [AaPictureTest]
- [ ] On a live Android Auto connection switch resolution, check the new frame and margins,
  and tap the four corners. Reconnect and check that the device retains its selection.
- [x] At scale 1 Android Auto has a keyboard on any device. [AaPictureTest]
- [ ] **Android Auto keyboard** Tap Search in Maps at scale 1. The keyboard opens on the device.
  Repeat in the preview, where touches land where they're drawn. Raise the scale until it's too
  large for the keyboard. The device's settings warn, in Android Auto mode only.
- [ ] **Preview after a mode change** Switch a profile to Android Auto as its settings open. Its
  preview doesn't show Slipstream's home.
- [x] Media, games, navigation prompts and the assistant play on the device's speakers. Calls,
  rings, alarms and notifications don't. [MediaPlaybackTest]
- [ ] **Sound on demand** With the device's radio on, play music on the phone. It moves to the
  device's speakers, with nothing heard from the phone. Skip a track, and it stays there. Pause, and
  the radio is back within 10 s.
- [x] Capture diagnostics summarize every five seconds of forwarded PCM16 (and the
  final partial window): sample count, peak, RMS/dBFS, full-scale and zero-sample
  counts/ratios (0–1). Full-scale samples indicate possible clipping, not proof
  of audible distortion; silence has RMS dBFS of negative infinity. Samples are
  neither retained nor changed. [Pcm16WindowStatsTest]
- [x] Sound on the device ignores the phone's volume. Media volume at 0 is lifted to its lowest step
  for the session, then put back. [ShellAudioTest]
- [x] The phone's music pauses when the device disconnects or Slipstream dies, but plays on where the
  device refuses sound. [ShellAudioTest]
- [ ] **Start of a song** With nothing playing for 10 s, play a song from its start. The device plays
  it from the first note.
- [ ] **Sound at disconnect** Disconnect with the phone's music on the device. The music pauses, with
  nothing heard from the phone. Repeat by updating Slipstream, and with a device that takes no
  sound, where it plays on.
- [ ] **Device takes the sound** With the phone's music on the device, switch to its radio. The
  music pauses, and stays paused until played again. After a short interruption it resumes.
- [x] Each device's settings choose where the phone's sound goes, the device unless changed, and it's
  kept. Where the device can't play it, Phone shows as picked and Device can't be, once it has
  connected. [SoundOutputTest]
- [ ] **Sound on the phone** With music on the device, set its Sound to Phone. About a second later the
  music plays on from the phone, or its headset, at the phone's volume, and the device's radio is back.
  Set it to Device, and the music moves back. Reconnect with Phone set: nothing plays on the device, and
  disconnecting doesn't pause the music.
- [ ] **Two devices** Check each nearby device has its own button and each disabled device
  has a separate notification. Act on one and check the other stays available.
- [ ] **Phone and device** Connect, verify live video and input, disconnect and reconnect.
  Check the session display turns off between connections. Repeat after a phone reboot.

[AndroidAutoBlockTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/AndroidAutoBlockTest.kt
[ShellAudioTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/ShellAudioTest.kt
[SoundOutputTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/SoundOutputTest.kt
[ShellBlockTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/ShellBlockTest.kt
[AttemptsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/AttemptsTest.kt
[BlockAndroidAutoTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/BlockAndroidAutoTest.kt
[BarModulesTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/BarModulesTest.kt
[FrameRateTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/FrameRateTest.kt
[NavbarTouchTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/NavbarTouchTest.kt
[ServiceProbeTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ServiceProbeTest.kt
[ServerStatsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ServerStatsTest.kt
[StreamStatsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/StreamStatsTest.kt
[DockTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/DockTest.kt
[DockingTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/DockingTest.kt
[EncoderTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/EncoderTest.kt
[ErrorCardTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/ErrorCardTest.kt
[ListeningServiceTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/ListeningServiceTest.kt
[RelayContentTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/RelayContentTest.kt
[AudioPauseDrainTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/AudioPauseDrainTest.kt
[IapChannelTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/IapChannelTest.kt
[ReconnectsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ReconnectsTest.kt
[ListeningTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ListeningTest.kt
[HoldStoreTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/HoldStoreTest.kt
[HoldTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/HoldTest.kt
[TurnTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/TurnTest.kt
[DeviceAndroidAutoTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/DeviceAndroidAutoTest.kt
[HomeKeysTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/HomeKeysTest.kt
[HomeLayoutTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/HomeLayoutTest.kt
[HomeNavigationTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/HomeNavigationTest.kt
[HomeStateTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/HomeStateTest.kt
[AaControlsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/aa/AaControlsTest.kt
[VehicleNowPlayingTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/VehicleNowPlayingTest.kt
[AaNightTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/aa/AaNightTest.kt
[ShizukuAccessTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ShizukuAccessTest.kt
[AaResolutionPrefsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/aa/AaResolutionPrefsTest.kt
[AaProjectionTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/aa/AaProjectionTest.kt
[AaPictureTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/aa/AaPictureTest.kt
[LoadableTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/LoadableTest.kt
[MediaPlaybackTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/MediaPlaybackTest.kt
[MacLookupTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/MacLookupTest.kt
[NavbarLookTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/NavbarLookTest.kt
[NearbyDevicesTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/NearbyDevicesTest.kt
[NoticeTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/NoticeTest.kt
[PairingTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/PairingTest.kt
[PhoneRemoteTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/PhoneRemoteTest.kt
[AccessoryWifiTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/AccessoryWifiTest.kt
[SavedWifiTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/SavedWifiTest.kt
[PrimaryJoinTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/PrimaryJoinTest.kt
[PressesTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/PressesTest.kt
[RefreshedTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/RefreshedTest.kt
[RemoteDimTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/RemoteDimTest.kt
[PhoneAddressTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/PhoneAddressTest.kt
[RemoteScreenTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/RemoteScreenTest.kt
[ServerTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/ServerTest.kt
[SetupTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/SetupTest.kt
[SettingsGrantTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/SettingsGrantTest.kt
[SetupIssueTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/SetupIssueTest.kt
[SetupWatchTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/SetupWatchTest.kt
[TopAppTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/TopAppTest.kt
[TaskbarTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/TaskbarTest.kt
[DeviceNoticeTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/DeviceNoticeTest.kt
[UpdatesInstallTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/UpdatesInstallTest.kt
[UpdatesListTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/UpdatesListTest.kt
[VersionsScreenTest]: ../slipstream-android/app/android-test/io/github/cfraz89/slipstream/VersionsScreenTest.kt
[OlderBuildTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/OlderBuildTest.kt
[WirelessPairingTest]: ../slipstream-android/app/scenarios/io/github/cfraz89/slipstream/scenarios/WirelessPairingTest.kt

### AutoKit projection checks

- [ ] On AutoKit, check that the stream heartbeat reports the minimum playout lead.
  Compare AA decoder output, queued keyframes and RTP output with receiver feedback.
  A still AA screen may have no new pictures while the relay keeps encoding.
- [ ] While parked, switch back to projection and toggle the lights. With the screen
  granted, a return or a changed night reading requests a configured keyframe.
  Compare receiver feedback, AA NIGHT write result and visible changes separately.
- [ ] Expand the connected AutoKit notification and tap Refresh A/V. Repeat the current
  NIGHT value, refresh AA video focus when idle and reclaim the screen with a configured keyframe.
  Only reopen playing media if still
  routed to the device and granted. Expect a brief gap. Confirm that a second tap within
  five seconds leaves the streams alone and that calls, speech and paused music stay put.
- [ ] If Refresh A/V cannot restore the displayed picture, use Reconnect in the
  notification. It closes the current session before reopening iAP and joins WiFi only
  when requested. After a manual Disconnect, Reconnect lifts that device's hold; do not
  automatically undo a user's intentional disconnect.

- [ ] Keep the native picture and run a static map, then navigation. A burst of refresh
  requests shares a 500 ms minimum interval with recovery after dropped frames. After a
  drop, wait for the queue to drain and a new keyframe before forwarding deltas.
- [ ] After six seconds without screen transport progress or an unexpected screen socket
  close on AutoKit, retry iAP before joining WiFi early. Stop the extra attempts after
  three windows, on a new session, or when disabled. A manual disconnect stays disconnected.
- [ ] During music playback, a nonexclusive AutoKit takeover can be rechecked after teardown.
  Reopen only for continuing playback, with the screen, no call or speech, and low priority.
  Selecting another source or pausing must never cause an unsolicited Play.
- [ ] Device display settings store Low, Normal or High touchpad sensitivity independently.
  One contact generates at most one rotary step until lift. Check all four directions and
  both Back buttons. Compare HID, mapping, binding and AA send logs.
- [ ] Test the steering-wheel voice key on and off the projected screen. AutoKit prewarm
  followed by release and a full press sequence should each trigger one mapped Voice tap.
  In Android Auto the default is Search. Check the selected assistant on the phone.
- [ ] In the device display settings, Android Auto microphone defaults to Auto. It prefers
  duplex CarPlay speech recognition. If unavailable, use a compatible vehicle input.
  If speech SETUP explicitly fails, Auto can try one other advertised duplex profile
  after teardown succeeds. A timeout or missing PCM ends the request. Speech only
  forbids fallback. Disabled blocks both.
  Check persistence after reconnect. There is no phone microphone permission or fallback.
- [ ] With sound on the vehicle, start Gemini from the wheel and the AA screen. A voice
  key or AA voice start permits one request within eight seconds, for up to 20 seconds.
  Verify that AA receives a successful microphone response only with the first valid
  PCM block. Cancel before that block, reconnect and confirm no old input is forwarded.
  Check the negotiated format, SETUP, first PCM delay, RTP underruns, silence, dropped
  frames and AA end reason in the report. These diagnostics do not save microphone samples.
- [ ] Test music playing, paused, and paused manually during Gemini. Confirm the media
  stream returns when Android resumes playback, without a forced Play. Repeat with a
  failed speech SETUP, missing PCM, an incoming call, another source and a disconnect.
  Check the music restore log and verify the old reader stops before reconnecting.

## Projection recovery

- [x] A connection advances from iAP to Wi-Fi, AirPlay, encoding and relay in order.
  Disconnect wins at each stage. A late result cannot advance a closed session.
  Only the matching notification generation and device can request Reconnect.
  [ProjectionTest], [NoticeTest], [DisconnectedTest]
- [x] Repeated receiver restarts exhaust a per-device budget. A fresh socket alone does
  not clear it. Authentication refusal waits for explicit Retry. [ProjectionTest]
- [x] Repeatedly accepted, short-lived Android Auto sockets back off independently.
  A pending approval keeps its original grace period. If only deltas arrive, request
  two fresh pictures before closing that AA socket. [AaProjectionTest], [ProjectionActionTest]
- [x] Android Auto video accepts only complete bounded Annex B access units. Malformed
  or dropped units invalidate dependent pictures; a configured IDR restores reference
  state, mixed SPS/PPS and picture data is not flagged as config-only, and a too-small
  codec input buffer is never given a truncated unit. Input dequeue is limited to 10 ms;
  failed decoder candidates release their resources before trying the next, and a configured
  codec with an unusable input slot is excluded for that AA session. Sustained picture
  demand without decoder output triggers recovery; idle time does not count. Fragmented
  messages must match the FIRST header's declared decrypted size exactly, including the
  message header. One-byte continuations are valid and never interpreted as message types
  or separately acknowledged. Incomplete TCP headers do not shift the next read.
  Empty ciphertext is rejected; an incomplete TLS write closes the AA socket.
  [AaVideoUnitTest], [ProjectionActionTest]
- [ ] **Parked, AA decoder recovery** Verify decoder startup, a lost video fragment,
  a full input queue, and a failed codec setup. Check the next configured IDR restores
  the picture without a full CarPlay reconnect; an exhausted AA retry budget closes
  only its own socket. An intentionally still screen must not be treated as lost input.
- [ ] **Package identity** Match the Actions run number to both the ZIP and APK
  names. Verify SHA256SUMS in the extracted directory. Compare the signing certificate
  with the installed package before attempting an update. Keep app data intact.
- [ ] **Parked, first connection** Check the installed build and commit in the app.
  Try each device with the phone locked and unlocked. Stop during iAP, Wi-Fi approval,
  AirPlay setup and the first frame. Confirm no second display, sound or automatic dial
  after Disconnect. Reconnect from the notification and the phone remote separately.
- [ ] **Parked, interrupted transport** Drop accessory Wi-Fi, restart the device, then
  interrupt just the AA server. Check that Bluetooth dropping after handover is harmless.
  Look for a configured keyframe and the relay phase. Confirm actual picture, audio sync,
  touch, rotary, Mercedes pad input, metadata and cover art on the device. An encoder
  heartbeat or audio feedback cannot confirm the displayed picture. Compare the
  5 s Screen TCP diagnostic samples: serialized frames, fully kernel-accepted
  frames, pending bytes, TCP acknowledgements/retransmits/window (if available),
  raw wire PTS, stream connection ID, and timing request/reply age. Even TCP
  acknowledgements do not prove receiver decode or presentation.
- [ ] **Parked, resource changes** Pause, change source, borrow audio for navigation,
  speech and a phone call. Switch the screen away and back. Check no automatic Play,
  screen takeover or interruption. If the receiver stays blank despite healthy queues,
  use Refresh A/V and then Reconnect. Check the resulting picture directly.
- [ ] **Parked, receiver resync** Stall screen transport or provoke repeated ForceKeyFrame
  after fresh configured IDRs. When the controller owns the screen and no interruption
  is active, allow one screen-only teardown/SETUP per session; preserve AA and audio.
  Verify the receiver actually displays the fresh reference. A repeated failure escalates
  to session recovery. Duplicate self-borrow returns the current state, never steals
  the screen. Explicit Reconnect first reclaims the projection if resources permit,
  then reopens only the screen stream with bounded TEARDOWN, SETUP and configured IDR
  waits. A resource takeover during recovery suspends it until resources return,
  preserving AA and audio. A failure or a second explicit Reconnect within 30 s
  of local recovery escalates to full session rejoin only when resources permit. Check the
  picture directly: local enqueue success is not presentation acknowledgement.
  Disconnect cancels an old request. Full rejoin waits for bounded TEARDOWN before Wi-Fi release.
  Hold back an RTSP /feedback reply and verify screen teardown and setup remain
  responsive; only one advisory feedback request is outstanding, with a 2 s timeout.
  A timed-out advisory request still waiting to be serialized is discarded; control and
  fire-and-forget requests retain their ordering.
- [x] Screen ownership assertions are single-flight with a three-second deadline;
  the accessory command loop continues to acknowledge events while waiting. A newer
  resource transaction invalidates a stale response, and screen ownership epochs
  prevent an old refresh from surviving a rapid loss/return. Both local and
  accessory ForceKeyFrame demands are latest-only and epoch-tagged. A returned
  screen requests a fresh reference; a queued frame completing across an epoch
  change cannot report the new screen ready. This is local state reconciliation,
  not proof of the receiver's presentation. [airplay tests]
- [x] AutoKit periodic configured IDR is opportunistic after 15 s of monotonic time
  since the last configured local admission, only with active screen ownership,
  a synced reference and a short queue. At most two attempts per admission window,
  at least three seconds apart; the shared refresh budget also applies. No periodic
  timeout alone causes a disconnect. Receiver-requested repair accounting excludes
  overlapping periodic refreshes. A remote demand expires after three seconds
  without a configured admission; expiry is not receiver rejection and cannot
  indefinitely block periodic recovery. [airplay tests]
- [x] AA transport startup still permits a placeholder frame so SETUP/RECORD
  need not wait for the phone. Each decoder gets a dedicated relay input; a
  Canvas notice, old producer, idle black draw or failed EGL swap cannot publish
  real-content readiness. Retiring an AA decoder immediately invalidates its
  readiness lease without discarding the held image; a late retirement cannot
  revoke a replacement. The first successfully submitted AA picture per
  encoder/input generation requests one configured IDR through the shared
  ownership/backpressure budget. Check the visible car display separately from
  the `AA content ready` local-submission log. [RelayContentTest]
- [x] A broken audio pipe triggers a bounded asynchronous media-pause command
  and drains/discards PCM immediately, including playback query and inert process
  preparation, instead of sleeping with an unread recorder. A single worker
  with no stale queue prepares the command, then a live capture may permit it
  before the absolute deadline. The retiring capture owns its pause attempt and
  muted route; replacement revokes it and cancels any admitted command before
  opening a new route. An already dispatched Binder pause cannot be recalled. Parked acceptance: end a
  playing session, reconnect promptly, verify no speaker burst or late pause of
  the replacement and inspect AudioFlinger overflow logs. [AudioPauseDrainTest]
- [x] Wi-Fi candidates use ordered callback snapshots and exact primary network
  handle proof, not synchronous property lookups inside callbacks. Successful
  binding must match the candidate handle. Stale callback generations cannot
  complete the join. If primary proof is unavailable, use the bounded existing
  local-only fallback; no direct reconnect solely on a scan abort. A 15 s Wi-Fi
  health sample shows network handle, bound state, signal, frequency, link speed
  and display interactive state; API 34+ low-latency locks do not guarantee
  screen-off radio power-save suppression. [WifiCandidateTest]
- [x] HID reports reconcile sustained desired and FIFO-admitted keys across
  devices; a dropped release retries when capacity returns, even if no more
  reports arrive. Rotary and pad pulses are atomic per report and not replayed.
  Distinct raw keys mapped to one AA action remain mapping-specific. [HID tests]
- [x] AA diagnostics count complete picture access units before decoder filtering,
  picture submissions and outputs, decoder/source epochs, unsigned raw AAP
  timestamp-delta range and missing/duplicate ticks. These are not wall-clock
  units or proof of displayed pixels. Audio diagnostics report per-stream
  feedback sample-rate extrema and local RTP packets prepared/submitted/dropped;
  do not infer receiver delivery or change audio resampling. [AaVideoUnitTest]
- [ ] **Parked, diagnostics acceptance** Compare physical display on/off and the
  AA picture input, submission and output counters. Switch screen ownership away
  and back while music is playing, verifying actual visible recovery and no
  unwanted seizure. Compare screen TCP progress and Wi-Fi health for the same
  session. A controller key/pad return must not remain held; verify native
  whole-card focus independently rather than interpreting a successful local send
  as an AA UI selection.
- [x] Advisory feedback still polls every second. Report successful local request-to-response count/min/max/mean
  every 10 s, measured at response receipt (not actor wakeup or TCP RTT), immediately
  on the first reply, stream identity changes, slow replies
  (at least 200 ms), or recovery. Timeouts and failures remain immediate warnings.
  [FeedbackDiagnostics tests]
- [x] Rust logcat records use their actual Android priorities. App log files retain
  Slipstream debug entries; normal RTSP/event payload traces and repeated iAP2 commands
  do not overwhelm the report, and warnings/errors remain visible. Now Playing progress
  logs are summarized without suppressing actual metadata transmission. [logcat tests]
- [ ] **Parked, cancel during recovery** With the accessory powered, interrupt Wi-Fi.
  During backoff, tap Disconnect in the notification. Let all three dial windows pass
  with Bluetooth still linked. Check there is no outgoing attempt. Reconnect once and
  verify only one projection opens. Repeat during an HFP call and check the link stays up.
- [ ] **Parked, repeated loss** After a streamed failure expect 2, 5 and 12 second
  session waits plus up to 500 ms jitter, subject to link rate limits and switch-off
  grace. Each recovery has at most three admitted outbound RFCOMM attempts, with a
  120 s wall-clock cap for new outbound attempts; an already accepted inbound
  channel can finish within one bounded 20 s grace, without spending new attempts.
  Pending link resets and occupied sockets do not spend attempts. An outbound
  connect is limited to 12 s, then first bytes to 3 s; inbound acceptance/first
  bytes have a 20 s lease, and accept-to-listen, first-byte and dispatch timing
  are logged separately. A live inbound channel defers competing dial/renewal
  timers; expired handshakes cannot promote a late read or release a newer
  dial. Admission also prunes logically expired unowned sockets before testing
  capacity if the Handler timeout is delayed. An already joined unclaimed early
  Wi-Fi route has a fixed maximum 40 s elapsed window through iAP negotiation,
  until the actual Wi-Fi claim. Repeated incoming sockets do not restart the
  deadline; a genuine relink may retry within the same window. Slot revocation is atomic with timeout, even if socket creation has not completed;
  late connects from an expired owner cannot claim a fresh slot. [IapChannelTest]
  A spare channel may remain parked only while a session is active. Verify Retry
  on exhaustion and cancellation on disable. Thirty seconds of continuous local relay
  progress replenishes the session budget. No extra retries should follow failed auth.

[ProjectionTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ProjectionTest.kt
[DisconnectedTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/DisconnectedTest.kt
[ProjectionActionTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/ProjectionActionTest.kt
[AaVideoUnitTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/AaVideoUnitTest.kt
[VideoStageStatsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/VideoStageStatsTest.kt
[Pcm16WindowStatsTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/Pcm16WindowStatsTest.kt
[FeedbackDiagnostics tests]: https://github.com/idkwhodatis/CatPlay/blob/d5f896ed7ff08ab341196c7303df76612cc1291f/carplay/catplay_carplay/src/carplay_tx/transmitter_impl.rs
[logcat tests]: ../slipstream-android/src/logcat.rs
[WifiCandidateTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/WifiCandidateTest.kt
[airplay tests]: ../libslipstream/src/airplay.rs
[HID tests]: ../libslipstream/src/hid.rs

[EncoderTeardownTest]: ../slipstream-android/app/unit-test/io/github/cfraz89/slipstream/EncoderTeardownTest.kt
