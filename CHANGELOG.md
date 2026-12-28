# Changelog

All notable changes to the Arsel Android SDK.

This project follows [Semantic Versioning](https://semver.org/). A breaking change costs every
integrator an app-store release, so the public API and the wire contract are frozen within a major
version: additive changes ship as minor releases, and anything breaking waits for `2.0.0`.

---

## [Unreleased]

### Breaking changes

Existing code builds as it is: the only function that changed is `setPushToken`, which has a new optional
parameter. These change what a call does. The backend stays compatible with every released SDK version, so
nobody has to update.

- **`identify()` with a different `externalId` now does a `reset()` first,** which gives a new anonymous ID
  and drops the stored email and phone number.
  It also ends the open session, so the next return to the app starts a new one and can trigger "app
  open" messages.
  *What to do:* pass the email and phone number again if they still apply, and do not keep the anonymous
  ID across logins.
- **An in-app message on screen closes when the person changes.** No dismissal is reported for it.
  *What to do:* nothing, unless you call `reset()` or `identify()` while a message you need is open.
- **After a logout, in-app messages wait until the server confirms it.** Without a connection none show.
  *What to do:* nothing, unless your app expects a message right after `reset()`. Do not rely on that.
- **The installation ID can change,** when the device lost its device secret and registers again.
  *What to do:* read it from the SDK when you need it instead of storing it for good.
- **`handlePushData()` also answers `true` for an Arsel push without a message.** It used to answer `false`
  for the backend's silent check.
  *What to do:* return when it answers `true`, and do not take it as a sign that a notification was shown.
- **Android starts your app's process about once a week for the push token check.**
  *What to do:* keep `Application.onCreate` free of work that expects a user, and call `Arsel.initialize`
  there.
- **A device registers without a push token.** Before, a phone without Firebase, or in an organization with
  push switched off, never registered, so it got no in-app messages. It now registers for the inbox
  and in-app messages, and again when a token comes: usually one registration with `push-fcm`, and two on
  the first start of an app that hands over the token itself. After the update every device registers once more.
  *What to do:* an app without push now sends device details too. Check the Data safety form in Google Play
  against [Data safety](docs/data-safety.md).
- **A device your server linked can move to an anonymous contact.** This affects you if your server links
  devices with `POST /v1/push/devices` and the app never calls `identify()`. The registration after the update
  names the anonymous ID, so the device moves once, and again when a phone without a push token gets its first.
  *What to do:* call `identify()` in the app, or link the device again after the update.

### Added

- **App inbox.** `Arsel.inbox` holds the messages saved for the person using the phone, with an unread
  count and functions to mark them viewed, read or clicked, to delete them, to refresh and to listen for
  changes. Your app draws the screen. It works offline and without push. See [App inbox](docs/inbox.md).
- **The push token is checked about once a week, even if nobody opens the app.** Google can drop
  the registration of a live phone, and the phone finds out only when it asks. A small WorkManager
  job now asks, and reports a token that changed. It opens no session, fetches no in-app messages,
  shows nothing, and does not run in an app without Firebase or after an opt-out.
- **Firebase installation IDs are accepted as the push address.** An app that switches on
  `firebase_messaging_installation_id_enabled` (Firebase Messaging 25.1.0 and later) gets no token any
  more, so its devices had no push address. An app with its own messaging service passes the ID to
  `setPushToken(id, isInstallationId = true)`. Leave the setting off until sending to such an ID has been
  tested with Arsel. Older Firebase versions work as before.

### Fixed

- **Large in-app answers were cut off.** Only the first 4096 characters were read, so a device with
  a few messages, or one long one, showed none.
- **An event could be lost while the queue was being sent.** An event tracked at the moment the
  background sync removed delivered requests could be overwritten.
- **After a logout, the last person's in-app messages could still appear.** `reset()` now removes
  them from the device. Events tracked until the server confirms are kept and sent as usual.
- **`identify()` with another `externalId` left the device on the previous person's contact.** The
  first login of an anonymous user still keeps the anonymous id, so their history merges as before.
- **A device that lost its device secret could never report again until a reinstall.** It now comes
  back with its push token. An opt-out stays in force, also when the server no longer knows the device.
  A route the server does not have no longer costs the device its secret either.
- **An opt-out made offline was lost when the next person opted out too.** The second one replaced it. Both
  now go out, each for the person who made it.
- **Events waited while the organization had push switched off.** The server then refuses the device's
  registration, and everything behind it in the queue stayed there until it was dropped after seven
  days. Events and an opt-out now go out regardless, at their usual pace. Only an opt-out made after a
  logout waits until the server has taken the logout, or it would unsubscribe the person who left. The
  registration is tried again when the app is used, after a wait of its own of up to 7.5 minutes.
- **An opt-out made offline was dropped after seven days.** It now stays queued until it is delivered.
  While it cannot be sent, it delays nothing else and does not wake the app.
- **`handlePushData()` answered `false` for an Arsel push without a message.** The backend's weekly
  silent check carries only `arsel_v`, so an app with its own `FirebaseMessagingService` could show it
  as a blank notification. Nothing is shown for it, no delivery is reported and no session starts.

## [1.3.3] — 2026-11-22

### Fixed

- **A process started in the background opened a session and fetched in-app messages.** A push,
  a scheduled job or a boot broadcast starts the app's process without showing it, and
  `Arsel.initialize` treated every process start as an app open: it emitted
  `arsel.session_start` (closing the previous session with `arsel.session_end` first) and fetched
  the in-app catalogue. One broadcast push to an app's whole install base therefore became a
  fabricated session per device — inflating session counts, firing app-open automations and
  in-app triggers for people who never opened the app — and a burst of requests within seconds.
  Sessions now open only when an Activity is on screen, as documented; a background start
  loads the persisted catalogue without fetching it, and the first real foreground refreshes it.
  Apps need no change beyond upgrading.

## [1.3.2] — 2026-11-04

### Fixed

- **A logged-out device kept receiving the previous user's pushes.** `reset()` rotated the
  anonymous id, but the next sync reported it through the device-state call, which carries no
  anonymous id — so the subscription stayed bound to the contact who logged out, and their
  transactional and automation pushes kept reaching the handset. `reset()` now re-registers under
  the new anonymous id, which moves the subscription to it. A sync after a logout also always
  registers, so a process killed mid-logout still completes it on the next foreground. Nothing is
  unsubscribed.
- **`isArselData()` missed the in-app sync ping.** It recognised notification envelopes only, so a
  host that gates its own `FirebaseMessagingService` on it handled Arsel's `arsel_iam_sync` pushes
  itself and in-app messages never refreshed. It now claims them too. Calling `handlePushData()`
  first and falling through on `false` remains the recommended pattern.

## [1.3.1] — 2026-09-17

### Fixed

- **Nothing was sent from R8-shrunk release builds on current AGP.** WorkManager 2.9.x and the
  Room 2.5 it brings keep `InputMerger` subclasses and `WorkDatabase_Impl` but not their no-arg
  constructors, and R8 full mode on AGP 9 strips them. Depending on which Room version the app
  resolves, either every WorkManager job fails with `Could not create Input Merger` — so the drain
  never runs and no event, registration or engagement leaves the device — or the app crashes at
  launch. The SDK logged nothing under `Arsel` in the first case. `core`'s consumer rules now keep
  both constructors; apps need no change beyond upgrading. This also repairs WorkManager for the
  rest of the host app, which was broken the same way.

## [1.3.0] — 2026-09-08

### Added

- **Images in in-app messages.** The presenter loads a message's image off the main thread and
  draws it above the headline, which is what `IMAGE_ONLY` had always needed and never had. The
  view stays hidden until it has something to draw, so a slow network never leaves a gap the text
  then jumps past, and a failed load removes the view and keeps the message — a blank rectangle
  reads as a product bug in a way that "no image" does not.

- **Four in-app layouts: `HALF_INTERSTITIAL`, `ALERT`, `FORM` and `RATING`.** The first anchors
  the panel to the lower half so the app stays partly visible; the second is the compact, centred,
  text-only alert shape, and never draws an image even when the campaign carries one.

  `FORM` and `RATING` draw inputs — text, email, tel, dropdown, radio, checkbox and a star/NPS
  rating — and report the answers on a new `submitted` beacon. A required field left empty blocks
  submission and focuses itself rather than sending a partial answer. Answers are keyed by
  `fieldId`. The bundle deliberately does not carry the destination property, so the SDK cannot
  name where an answer lands; the API resolves each id against the campaign it stored.

- **Custom HTML messages.** The `CUSTOM_HTML` layout renders markup written in the Arsel dashboard
  instead of a headline, body and buttons. It draws into a `WebView` loaded with a **null base URL**, which gives the page an opaque origin with no
  same-origin access to the app's files or `content://` providers. There is **no
  `addJavascriptInterface`** — an injected object is reachable by reflection from the page and is
  the largest remote-code-execution surface an Android app can hand out. File and content access,
  DOM storage, databases, geolocation and multiple windows are all off, and media needs a gesture.

  JavaScript is off unless the campaign's author explicitly enabled it.

  With script on, the creative talks to the SDK over a `WebMessagePort` channel, which carries strings only — the page can describe an intent
  but can never name a Java method, class or field. It posts
  `arsel:dismiss`, `arsel:track`, `arsel:button`, `arsel:submit` and `arsel:resize` — and it posts
  them with `parent.postMessage`, exactly as it would on the web, because the SDK injects a shim
  that forwards those posts. **One snippet works unchanged on web, iOS and Android.**

  A button is named by id and resolved against the campaign's own buttons, so markup can ask for an
  action the author defined but can never invent a destination. Submissions are bounded, heights are
  clamped to 90% of the screen, and a tap that would navigate the sandbox opens in the system
  browser instead. See the web SDK's `docs/custom-html-messages.md` for the authoring contract.

- **`arsel:track` from a custom-HTML creative carries properties.** They ride the same `track()`
  the host app uses. Keys and values are bounded, and a value that is not a string, finite number
  or boolean is dropped rather than serialised — the API types properties as primitives. A
  malformed property never costs you the event.

  Every layout above is withheld by the API from any build below 1.3.0, so an older SDK is never
  offered a layout it cannot draw and nothing has to be released in lockstep.

### Fixed

- **Backoff is no longer reset by every enqueued event.** Retry timing came from WorkManager, whose
  attempt count is reset by the `APPEND_OR_REPLACE` policy the queue needs for correctness — so an
  app that kept calling `track()` while rate-limited retried roughly every 10s indefinitely. The wait
  is now computed by `RetryPolicy` and persisted, so it survives that reset; WorkManager still
  supplies the wakeups, but a gated run does no network.

- **`Retry-After` is honoured.** The header was fully parsed and then discarded — nothing read
  `Response.retryAfterMs`. It is now the floor on the retry wait, jittered on top.

- **Jittered backoff.** The curve (5s, doubling, capped at 5 minutes) carries up to 50% jitter, so a
  fleet whose devices all regain connectivity at once does not return to the server in lockstep.

- **A drain is abandoned only after failures it actually had.** The give-up rule counted WorkManager
  run attempts, and a wakeup that arrives while the wait is still running is one of those — so the
  new pacing would have spent the eight-attempt budget on runs that never touched the network. It
  now counts consecutive failed drains, and abandoning the wakeup chain leaves the persisted wait in
  place, so the drain a later enqueue schedules still sits it out.

## [1.2.0] — 2026-09-02

### Added

- **`arsel.app_installed`.** Emitted once, on the first launch after the app is installed, ahead of
  that launch's `arsel.session_start`. Carries `app_version`, `sdk_version` and `platform`. Its flag
  lives beside the rest of the SDK's state, which the OS deletes with the app, so a reinstall counts
  again while `reset()` and `optOut()` do not.

  **Devices that already have your app get no install event when they update to this version.** They
  are seeded silently on their first launch: emitting would have reported the entire installed base
  as installs on the day you shipped. Install-based segments start empty and fill forward.

---

## [1.1.0] — 2026-08-23

### In-app messaging

Messages authored in Arsel now render inside the host app, with no notification permission and no
prompt of any kind.

The division of labour is the design: the server resolves audience, consent, campaign window,
grants and lifetime caps into a per-device catalogue, and the SDK evaluates only the trigger and
its session-scoped caps locally — so drawing a message costs no network round-trip and works with
no connection at all.

- Four trigger types resolve from events the SDK already emits: app open (from
  `arsel.session_start`, not the raw foreground callback, which is rate-limited and would fire for
  a two-second tab-out), screen views, and custom events.
- `Arsel.screen(name, properties)` — records a screen view. One event, two consumers: it reaches
  segments and automations exactly as `track()` does, and it is the trigger source for
  screen-scoped messages. Deliberately not a `track()` convention name, because the backend treats
  a screen view and a custom event of the same name as different trigger types.
- `Arsel.setInAppMessagingEnabled(enabled)` — holds messages back for the moments a host knows are
  wrong, such as a checkout step. Not persisted: it describes the current screen, not the device.
- Five layouts — modal, top and bottom banners, fullscreen, image-only — drawn in code rather than
  from XML, so the library ships no layout resources to collide with a host app's own.
- Impressions, clicks and dismissals are reported through the existing durable queue, so they
  survive an offline spell and process death. An impression is recorded only once the view is
  actually attached: a message abandoned during its delay window leaves no trace at all.
- A reserved `arsel_iam_sync` push refreshes the catalogue and renders nothing. It is handled
  before the message parse, the claim and the delivered engagement, so a sync ping can never book
  delivery against a campaign that was never sent.

### Changed

- `ApiClient` gains a conditional `get()`, and `classify()` now treats `304 Not Modified` as a
  success. Without that branch a conditional request falls through to a permanent failure and the
  cache is discarded on every successful revalidation — the opposite of what the request asks for.
- `ForegroundWatcher` tracks the resumed Activity behind a `WeakReference`, so a message is drawn
  into the screen actually in front of the user rather than one sitting behind a dialog.
- **`baseUrl` accepts plain http for loopback** — `localhost`, `127.0.0.1` and `10.0.2.2`, the last
  being the only address an emulator can reach the developer's host on. Without it "run the backend
  locally" is impossible on Android, which is exactly where every integration starts. The match is
  anchored, so `http://localhost.evil.com` cannot slip through on a prefix.
- **`Builder.build()` no longer throws.** It ran from `Application.onCreate`, so an invalid key took
  the host app down at launch — contradicting this SDK's own "never crashes the host" invariant,
  which `initialize()` could not enforce because the throw happened before it was called.
  `initialize()` now logs, declines to start, and keeps the reason readable via
  `diagnostics().configError`, which answers even before initialization since that is the state it
  describes. The four rules now match the web and iOS SDKs exactly, including the `pub_` prefix
  check that catches a secret API key compiled into an APK.

### Fixed

- **A notification with no resolvable icon rendered as a blank square.** `applicationInfo.icon` is
  itself `0` when the host declares no `android:icon`, so the "use the app icon" fallback resolved
  to resource 0. It falls back to a system icon now and logs at error level naming the two ways to
  fix it properly — a silent blank icon is the kind of thing an integrator ships without noticing.
- **The FCM token is re-requested when none was captured.** `requestCurrentToken()` fired exactly
  once, from `initialize()`, with no retry and no way for the host to re-trigger it; a cold start
  with no network answers `SERVICE_NOT_AVAILABLE`, and a handset whose GMS check-in has not landed
  answers `AUTHENTICATION_FAILED`. `onNewToken` masks this on a fresh install because a token gets
  created, but it fires only on creation or rotation — so an app that already uses Firebase and
  adopts this SDK could be left unreachable by one unlucky cold start until the token happened to
  rotate. The retry hangs off `syncDeviceState()`, which already runs on every foreground.
- **An http loopback `baseUrl` retried forever with no event ever sent.** `ApiClient` cast the
  connection to `HttpsURLConnection`, so a non-TLS URL threw `ClassCastException`, which the method
  swallowed as a retryable network error.

## [1.0.0] — 2026-08-17

First public release. Two subsystems in one artifact, deliberately independent of each other.

### Events and identity — `sa.arsel:core`

Works on a handset that has never granted notification permission, has no FCM token, and does not
have Firebase on the classpath at all.

- `Arsel.track(name, properties)` — durable custom events, queued to disk and drained by
  WorkManager, so they survive process death, offline periods and app kills.
- `Arsel.identify(externalId, email, phoneNumber)` — everything tracked beforehand under the
  anonymous identity merges onto the contact it resolves to. `email` and `phoneNumber` are
  shape-checked client-side; a changed `externalId` drops the previous identity's stored email and
  phone rather than carrying them onto a different person.
- An anonymous identity minted at first run and persisted, exposed by `Arsel.getAnonymousId()`.
  Distinct from the installation id, which names the handset — `reset()` rotates the anonymous id so
  a shared device never hands the next user the previous one's history.
- Automatic `arsel.session_start` / `arsel.session_end`, derived from foreground/background
  transitions with no timers. A session ends after 30 minutes away, and the end event is emitted on
  the next foreground backdated to when the app actually left. A user who never returns produces no
  `session_end` — a fabricated end time is worse than a missing one.
- The `arsel.` event-name prefix and the `arsel_*` push data keys are reserved and refused to hosts,
  so a customer's own names can never collide with the SDK's.

### Push notifications — `sa.arsel:push-fcm`

Firebase glue only. `core` never touches a Firebase type, which is what lets the events API run with
no Firebase present.

- Drop-in delivery: `ArselPushService` claims Arsel messages, renders the notification on a
  configured channel, and reports engagement. Hosts running their own `FirebaseMessagingService`
  call `Arsel.isArselData(data)` / `Arsel.handlePushData(...)` instead.
- Engagement reporting distinguishes `DELIVERED`, `DISPLAYED`, `SUPPRESSED` (with a reason),
  `OPENED`, `CLICKED` (action buttons only) and `DISMISSED`.
- Notification actions, deep links, images and per-campaign channel overrides.
- `Arsel.optOut()` — a durable, user-initiated opt-out, distinct from `reset()`, which is logout and
  leaves the device subscribed.
- Registration carries the anonymous id, so a push subscription lands on the same contact the events
  attach to. Backends that already know the signed-in user can bind authoritatively instead, via
  `POST /v1/push/devices` with the installation id.

### Reliability

- **Persist before send; confirm on 2xx.** Requests are queued to disk, removed by id, and the drain
  stops at the first retryable failure to preserve oldest-first ordering.
- Event sends carry an `Idempotency-Key` — the queued request's persisted id, identical across
  retries — closing the duplicate window between a server 2xx and a dequeue that never happened.
- The device secret is issued exactly once on first registration and presented as
  `X-Arsel-Device-Auth` on every subsequent mutation.
- Inbound messages are claimed in two phases, so a render failure releases the claim and FCM's
  redelivery gets another chance rather than suppressing the notification permanently.
- `Retry-After` is honoured on `429`.

### Operability

- `Arsel.diagnostics()` — a snapshot safe to paste into a support ticket: no FCM token, no device
  secret. Registration and subscription state, last response code and path, queue depths, permission
  state, channel importance, and whether Firebase is present.
- No callbacks into the host by design — a bug in a host callback invoked mid-teardown takes down a
  customer's app. Observation is by polling `diagnostics()`.
- Auto Backup and device-transfer exclusion rules for the SDK's preferences, so a restored backup
  never resurrects another device's installation identity.

### Documentation

A `docs/` set covering [events](docs/events.md), [identity](docs/identity.md),
[push notifications](docs/push-notifications.md), the [API reference](docs/api-reference.md),
[troubleshooting](docs/troubleshooting.md), [Play Data safety](docs/data-safety.md),
[migrating from CleverTap](docs/migrating-from-clevertap.md) and the
[wire reference](docs/wire-reference.md).
