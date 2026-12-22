# Privacy

**English** | [Українська](PRIVACY.uk.md)

BYD HUD does not automatically send crash reports, analytics, navigation data, screenshots, logs, or usage telemetry.

The vehicle position and route geometry option is off by default. With the option
enabled and location access granted, BYD HUD can use Android location updates during HUD output to
align vehicle position, heading and route geometry. This continues when the
app's interface is in the background and stops when HUD output stops. Full route
artifacts and detailed position records from this feature are saved only with
detailed logging enabled. Other navigation logs may also contain coordinates;
none of these records are uploaded automatically.

Live navigator-map diagnostics save only unique cropped HUD images when detailed
logging is enabled. Otherwise, no map image files are created. Full map frames
are used in memory for cropping/calibration and are not saved by the current
capture path. Previously recorded files are not removed by this change.

Navigator compatibility checks and patch attempts retain separate local reports
containing package/version identifiers, APK hashes, signing-certificate hashes,
component results, stages and error details. These reports have no automatic
expiry and are separate from navigation-log cleanup. Every user-requested log or
configuration ZIP includes all retained patch reports, regardless of selected
dates or logging switches, with the existing configuration-export sanitization.
They are not uploaded automatically.

If the background helper cannot reconnect to BYD HUD, its diagnostic record may include process and permission details, the app's service and package state, and a limited excerpt from Android's activity manager logs. This excerpt may mention other running apps even when a full Logcat recording is off.

BYD HUD also keeps a local, time-stamped history of its settings for diagnosis:
HUD output options, map and dashboard profiles, widget appearance, logging and
update preferences. This history records the settings used at the time, including
when detailed image logging is disabled, and is included with the selected days
in a user-requested log export. It does not read the navigators' private settings
or upload this history automatically.

## Optional developer mailbox

Mail is off until you register. Registration sends your nickname, optional vehicle description, public mailbox UUID, DiLink ID, app ID and app version to the developer’s service over HTTPS. With active consent, BYD HUD repeats this request for the same mailbox when first reporting the version or when it changes. Each new message to the developer includes the app ID and the version used to compose it.

The service uses the DiLink ID to bind the mailbox to your vehicle. Registration limits apply across apps on the vehicle. Sending limits apply separately to each app on that vehicle. BYD HUD encrypts the DiLink ID and a separate access secret using Android Keystore and keeps them while the mailbox is stored on this device. For an older mailbox without a saved DiLink ID, the app reads it from the vehicle and saves it after the server confirms the binding. Uninstalling removes the local copy of the ID, messages and secret. The DiLink ID alone cannot restore access.

The service stores the letters you exchange. The device acknowledges delivery after it saves an incoming letter. When you choose Reply, the app sends the original message ID with your reply. The app stores message and conversation IDs with your mail to keep replies linked.

With mail enabled, the first time you open an unread incoming message or mark it as read, the app sends its message ID to the service after delivery is confirmed. The developer sees the read status and the time the service received it. Offline receipts wait for a connection. Withdrawing consent discards pending receipts. Marking a message unread changes only its local status and does not trigger another receipt when you read it again. The update does not report previously read messages.

Developer announcements are on by default for new mailboxes. You can turn them off before registering or later in Mail settings. Personal messages will still arrive. Deleting your copy from Trash does not remove the developer's copy.

Withdrawing consent immediately stops local exchange and preserves saved letters. If you withdraw while offline, the app sends the change to the service before resuming mail exchange. Renewing consent keeps the same mailbox and restores the saved announcements preference. Messages from the inactive period are not delivered. Mail diagnostics and app exports exclude the mailbox secret, letter contents and the raw DiLink ID read by mail.

## Navigation log upload

A manual upload to Sentry starts only after you select the stored days, review the warning, choose `Send to developer` and confirm the optional comment dialog.

An empty or whitespace-only comment is omitted. Otherwise, the full trimmed comment is included in the Sentry event's additional data, and a shortened single-line form is used in its title. The comment is not added to the ZIP or technical logs. Without a comment, the event title contains the app version and the local date/time of confirmation.

**Mailbox details in log exports.** When you confirm an export, BYD HUD records whether mail is enabled locally. If it is, the navigation log ZIP includes your public mailbox ID and nickname. Anyone with the ZIP can see them, including recipients you select through another app. This also applies to `Save as…`. Manual Sentry reports include the ID as a tag and the nickname as additional data. These fields help the developer reply. They exclude the mailbox secret, messages, vehicle description and DiLink ID.

Withdrawing consent stops new exports from including the contact details. It does not change an export already confirmed, even if it is still being prepared. This mailbox information is not added to vehicle configuration exports.

The uploaded ZIP is the same complete archive offered through Android's normal share chooser. Depending on enabled diagnostics, it can contain:

- exact coordinates, routes, streets, navigation instructions, and search text;
- Waze screenshots and direct-channel maneuver, lane, or alert images;
- BYD HUD event, navigation, SOME/IP transmission, and recorded full-system logcat files;
- Shanghai test evidence: UDP network packet captures, raw received SOME/IP messages, ADAS readings, and before/after system snapshots of location services, network interfaces and routes, and running processes;
- data from both public and app-private log storage for the selected days.

Shanghai evidence is included with its selected storage day. Location snapshots may contain the vehicle's real last-known coordinates in addition to the simulated route; network snapshots and packet captures may contain IP and MAC addresses and other network identifiers. These diagnostic files are not covered by the network-identifier masking described below for the separate vehicle configuration archive.

Each explicit upload uses its own Sentry client, sends one event with one ZIP attachment, waits for that transfer's result, and closes its client. Another upload can start after the 30-second admission cooldown while an earlier transfer continues. Automatic crash, ANR, session, breadcrumb, tracing, profiling, screenshot, view-hierarchy, and replay collection are disabled. Failed uploads are not retried in the background.

Selected source logs are not deleted after an upload. The temporary ZIP is deleted when Sentry delivery succeeds, fails or is interrupted. A ZIP at or above 39,000,000 bytes is never submitted to Sentry: the user can share that same file through another app, or cancel to delete it immediately. Files passed to Android's share chooser follow the existing local share-cache cleanup.

## Android share chooser

Choosing `Another app` sends the ZIP only to the Android application selected by the user. The selected recipient's own privacy policy then applies.

## Vehicle configuration archive

`Export configuration` is a separate user-requested export. It includes available device, package, permission, process, display, audio, network, HUD/dashboard and SOME/IP diagnostics, a BYD feature-ID catalog, and supported read-only vehicle values. It never changes vehicle modes, repairs permissions, or requests ADB authorization solely for this export. Existing authorization enables more readings and file access.

The archive also includes diagnostically relevant stock APKs and their splits, native libraries and dependencies, framework implementations, dashboard executables and selected configuration, including complete CarSettingsPlugins. Unrelated apps, private app data, accounts, navigation routes and recordings are not read. In text diagnostics and configuration, network identifiers are replaced with stable per-archive aliases and sensitive values are redacted. Binary firmware files are copied unchanged for analysis and may contain vendor-embedded data; no binary-level anonymization is promised. Share the archive only with a trusted recipient.

Stock navigation frameworks such as HMS/Petal are collected as read-only system
binaries for compatibility analysis, not as private user route history.

After reviewing the warning, choose `Share` to open Android's share chooser or `Save as…` to write a single ZIP to a location you choose. Only sharing splits large exports into volumes of up to 1 GB. Opening the chooser does not confirm delivery. Configuration exports never use Sentry. The saved copy remains at the selected location after automatic cleanup.

The temporary files expire 15 minutes after archive creation finishes. Their absolute creation and expiry timestamps are stored outside the ZIP, survive process restarts, and are never renewed by sharing, retrying or closing the card. Cleanup runs independently of HUD. Overdue archives left while the app or car was off are removed on the next allowed execution; older owned exports are included using their last-write timestamp. Closing the card hides it without immediate deletion. Cancelling collection removes that operation's unfinished files. A recipient that has not opened a queued volume before expiry may no longer be able to read it.
