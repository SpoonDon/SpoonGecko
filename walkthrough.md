# Security Summary

**Reviewed Files**: 77
**Issues Resolved**: 6

### Issues Resolved
| Area | File | Line | What Was Happening | Impact | Status | How It Was Fixed |
|---|---|---|---|---|---|---|
| Post-Verification Update APK Replacement | `app/src/main/java/com/spoongecko/browser/AppUpdateManager.java` | 572 | After verifying an update APK's package name and signing certificate in a deleted temp file, the app launched the Android installer against the shared public `MediaStore` download URI, creating a window where another app could swap the APK before installation. | High | Fixed | Copied and verified the APK (capped at 512 MB) inside private read-only staged storage (`UploadFileProvider`) and passed that immutable staged URI directly to the package installer. |
| Unvalidated Update Redirect & Release Hosts | `app/src/main/java/com/spoongecko/browser/AppUpdateClient.java` | 182 | The update checker accepted any `https://` URL during release HTTP redirects, metadata JSON parsing, cached release loading, and release-page links instead of restricting targets to trusted GitHub domains. | Medium | Fixed | Added `isTrustedGitHubUrl` (HTTPS, no URL userinfo, strict `github.com` / `*.github.com` / `*.githubusercontent.com` host matching) across release redirects, asset URLs, cached metadata, and `openReleasePage`. |
| Unvalidated URI Schemes in Internal & Extension Tabs | `app/src/main/java/com/spoongecko/browser/ExtensionManager.java` | 1061 | Extension `tabs.create`, `tabs.update`, `optionsPageUrl`, `homepageUrl`, Settings history launches, and long-press "Open link in new tab" passed URLs directly to `GeckoSession.loadUri` without scheme filtering, bypassing `triggerUri` guards for `file://`, `javascript:`, or privileged `about:` URIs. | High | Fixed | Restricted extension/internal tab loading to `https`, `http`, `moz-extension`, `extension`, and `about:blank`, limited extension homepages to HTTP/HTTPS, and blocked web-originated `file://` / unsafe schemes in `MainActivity.onOpenInNewTab`. |
| Cleartext HTTP Remote Extension Install & Restore | `app/src/main/java/com/spoongecko/browser/ExtensionManager.java` | 542 | Installing remote `.xpi` add-ons from URL and restoring extensions from backups accepted unencrypted `http://` URLs, exposing package downloads to network interception or downgrade. | Medium | Fixed | Enforced `https://`-only validation (`isHttpsUrl`) in `ExtensionManager.installFromUrl`, `ExtensionManager.restoreNext`, and `ExtensionsActivity`'s URL install prompt while preserving local SAF file installs. |
| Incognito Download History Persistence | `app/src/main/java/com/spoongecko/browser/DownloadStore.java` | 125 | Downloads started from private browsing tabs were saved to `downloads_history.json` on disk alongside normal downloads, retaining source URLs, referrers, and filenames after private tabs closed. | Medium | Fixed | Propagated `isPrivate` from private tabs through `DownloadRequest` and `DownloadEntry`, excluded private entries from disk serialization, and purged finished private download records and notifications when all private tabs close. |
| Unbounded File Staging & Missing Context Path Guard | `app/src/main/java/com/spoongecko/browser/FilePicker.java` | 1988 | Stream staging had no byte cap (allowing infinite provider streams to exhaust cache storage), local file copies did not open the canonicalized file directly, and nullable-context `openBestStream` overloads weakened private-dir checks. | Medium | Fixed | Added a 512 MB cap in `copyStream`, failed closed when `context` is null in `isRestrictedLocalFile`, opened canonical regular files in `copyLocalFileToCache`, and removed null-context `openBestStream` overloads. |

### Safeguards Verified
| Area | File | How It's Protected |
|---|---|---|
| Exported Component & Backup Surface | `app/src/main/AndroidManifest.xml` | Internal activities (`BrowserWindowActivity`, `SettingsActivity`, `ExtensionsActivity`, `DownloadsActivity`) and `UploadFileProvider` set `android:exported="false"`, and `android:allowBackup="false"` prevents adb/cloud extraction of local data. |
| File Provider Path Containment | `app/src/main/java/com/spoongecko/browser/UploadFileProvider.java` | Enforces canonical path containment within app `uploads/`, `uploads/capture/`, and `downloads/` roots, rejects `..` traversal, and restricts `staged/` and `downloads/` URIs to read-only access. |
| Parameterized Room & SQLite Queries | `app/src/main/java/com/spoongecko/browser/HistoryRepository.java` | History and bookmark lookups and deletions bind all arguments via Room DAOs and `?` placeholders (`SuggestionRanker.escapeLike`) with no raw string concatenation. |
| External Intent Sanitization | `app/src/main/java/com/spoongecko/browser/MainActivity.java` | Incoming `ACTION_VIEW` intents only accept `http`/`https`, and outgoing `intent:` URIs clear `Component`, `Selector`, `ClipData`, `SourceBounds`, `Extras`, and URI grant flags while rejecting self-targeting and unsafe schemes. |
| Private Tab & Favicon Isolation | `app/src/main/java/com/spoongecko/browser/TabPersistence.java` | Excludes `isPrivate` tabs from disk (`tabs_state.json`) and instance-state bundles, while `FaviconStore` isolates incognito icon fetches in memory and rejects SVG or oversized `data:` icons. |
| Escaped HTML Error Pages | `app/src/main/java/com/spoongecko/browser/ErrorPages.java` | Escapes all dynamic URL and error strings (`esc(...)`) before rendering error pages and restricts proceed/fallback buttons to `http`/`https`. |
| Immutable PendingIntents | `app/src/main/java/com/spoongecko/browser/DownloadEngine.java` | Marks all service and notification `PendingIntent` instances across `DownloadEngine`, `AppUpdateManager`, and `MediaPlaybackService` with `PendingIntent.FLAG_IMMUTABLE`. |

## PoC Verification

### Post-Verification Update APK Replacement
#### Summary
| Field | Value |
|---|---|
| Issue Type | Time-of-Check to Time-of-Use (Shared Storage APK Swap) |
| Impact | High |
| Affected File | `app/src/main/java/com/spoongecko/browser/AppUpdateManager.java:572` |
| Test Scenario | `DownloadEntry` pointing to a shared `MediaStore` URI `content://media/external/downloads/42` where an attacker app overwrites the file after `archivePackageInfo` signature validation finishes. |

#### How It Was Fixed
The downloaded APK is copied (bounded to 512 MB) into a private app-internal file under `cache/uploads/update_verified_*.apk` before verifying the package name and SHA-256 signing certificate digest, and that immutable read-only `UploadFileProvider` URI (`content://com.spoongecko.browser.uploads/staged/...`) is passed directly to `ACTION_VIEW`.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | Installer trigger reaches `AppUpdateManager.promptOrInstallApk` (`AppUpdateManager.java:510`) | Calls `verifyApkAsync` before launching installer |
| 2 | `stageAndVerifyApkMatchesAppSignature` (`AppUpdateManager.java:572`) copies the APK into private `UploadFileProvider.stagedRoot` within 512 MB limit and validates `packageName` and SHA-256 signing certificates | Verified APK now resides in private read-only storage |
| 3 | `openVerifiedStagedApk` (`AppUpdateManager.java:534`) grants read-only access to `UploadFileProvider.uriForStagedFile` | **Handled Safely** (external apps cannot swap the verified APK) |

#### Conclusion
**Fix Verified** - Because signature verification runs on a newly staged copy inside private app storage and the installer reads from that read-only `UploadFileProvider` URI rather than public `MediaStore`, swapping the public download after verification no longer affects installation.

### Unvalidated Update Redirect & Release Hosts
#### Summary
| Field | Value |
|---|---|
| Issue Type | Untrusted Update Redirect and Release Asset Origin |
| Impact | Medium |
| Affected File | `app/src/main/java/com/spoongecko/browser/AppUpdateClient.java:182` |
| Test Scenario | HTTP `302` redirect or spoofed JSON payload containing `Location: https://evil.example/release.apk` or `https://github.com@evil.example/app.apk` passed into update parsing or `openReleasePage`. |

#### How It Was Fixed
`AppUpdateClient.isTrustedGitHubUrl` verifies HTTPS, rejects embedded `userinfo@`, strips whitespace/control characters, and allows only `github.com`, `*.github.com`, or `*.githubusercontent.com` hosts in redirects, release JSON parsing, cached metadata loading, and `AppUpdateManager.openReleasePage`.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | Malicious URL `https://github.com@evil.example/app.apk` enters `fetchLatestRelease` redirect or `parseReleaseJson` (`AppUpdateClient.java:182, 259`) | Enters URL validation |
| 2 | `parseHttpsHost` (`AppUpdateClient.java:317`) detects non-null `getUserInfo()` / non-GitHub host and returns `null` | `isTrustedGitHubUrl` evaluates `false` |
| 3 | Redirect returns `FetchResult.error` or JSON drops the untrusted `apkDownloadUrl` / `htmlUrl` | **Handled Safely** |

#### Conclusion
**Fix Verified** - Only URLs without embedded credentials targeting official GitHub or GitHub CDN domains are accepted across redirects, cached update records, APK downloads, and release page navigation.

### Unvalidated URI Schemes in Internal & Extension Tabs
#### Summary
| Field | Value |
|---|---|
| Issue Type | Privileged URI Scheme Navigation Bypass |
| Impact | High |
| Affected File | `app/src/main/java/com/spoongecko/browser/ExtensionManager.java:1061` |
| Test Scenario | Extension manifest `homepageUrl`, `browser.tabs.update({ url: "file:///data/data/com.spoongecko.browser/files/tabs_state.json" })`, or web `<a href="file:///...">` opened via long-press "Open link in new tab". |

#### How It Was Fixed
Added `ExtensionManager.isAllowedExtensionTabUrl` allowing only `https`, `http`, `moz-extension`, `extension`, and optional `about:blank`, enforced it across extension tab callbacks, `ExtensionsActivity`, `SettingsActivity`, and `MainActivity.openExtensionTab`/`openFromSettings`, and blocked non-file-tab `file://`, `javascript:`, `content:`, `intent:`, and `android-app:` URIs in `MainActivity.onOpenInNewTab`.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | `file:///data/data/com.spoongecko.browser/files/tabs_state.json` enters `onUpdateTab` (`ExtensionManager.java:1061`) or `onOpenInNewTab` (`MainActivity.java:1488`) | Enters scheme validation |
| 2 | `isAllowedExtensionTabUrl` (`ExtensionManager.java:521`) or opener-scheme check (`MainActivity.java:1501`) detects `file` scheme from a non-`file://` origin | Scheme check fails |
| 3 | Callback completes with `AllowOrDeny.DENY` or returns before creating a tab / calling `session.loadUri` | **Handled Safely** |

#### Conclusion
**Fix Verified** - Neither extensions, manifest metadata, settings history entries, nor long-pressed web links can trigger privileged `file://`, `javascript:`, or `about:config` navigations.

### Cleartext HTTP Remote Extension Install & Restore
#### Summary
| Field | Value |
|---|---|
| Issue Type | Cleartext Extension Package Transport |
| Impact | Medium |
| Affected File | `app/src/main/java/com/spoongecko/browser/ExtensionManager.java:542` |
| Test Scenario | Remote install prompt or JSON extension backup entry specifying `"url": "http://addons.example.org/ext.xpi"`. |

#### How It Was Fixed
Introduced `ExtensionManager.isHttpsUrl` (requiring `"https"` scheme, empty userinfo, and valid host) and enforced it in `ExtensionManager.installFromUrl`, `ExtensionManager.restoreNext`, and `ExtensionsActivity`'s URL install dialog.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | `http://addons.example.org/ext.xpi` arrives at `installFromUrl` (`ExtensionManager.java:542`) or `restoreNext` (`ExtensionManager.java:867`) | Enters TLS validation |
| 2 | `isHttpsUrl` (`ExtensionManager.java:505`) checks scheme equals `"https"` | Check fails on `"http"` |
| 3 | Request aborts immediately with user feedback before contacting `WebExtensionController.install` | **Handled Safely** |

#### Conclusion
**Fix Verified** - Remote extension packages can only be fetched or restored over HTTPS, preventing cleartext network tampering and downgrade attacks.

### Incognito Download History Persistence
#### Summary
| Field | Value |
|---|---|
| Issue Type | Private Browsing Metadata Leakage to Disk |
| Impact | Medium |
| Affected File | `app/src/main/java/com/spoongecko/browser/DownloadStore.java:125` |
| Test Scenario | User downloads `https://sensitive.example/report.pdf` from an active incognito (`tab.isPrivate == true`) tab and closes all private tabs. |

#### How It Was Fixed
Propagated `isPrivate` through `DownloadRequest` and `DownloadEntry` from private tabs in `MainActivity`, excluded `e.isPrivate` items from `downloads_history.json` in `DownloadStore.saveAsync`, and invoked `DownloadEngine.clearPrivateFinishedEntries()` in `MainActivity.onTabsChanged` when no private tabs remain open.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | Private tab download arrives at `MainActivity.onDownloadResponse` (`MainActivity.java:1966`) | Creates `DownloadRequest` with `isPrivate = true` |
| 2 | `DownloadStore.saveAsync` (`DownloadStore.java:125`) skips `e.isPrivate` entries before serializing `downloads_history.json` | Private URL, referrer, and filename never written to disk |
| 3 | Closing the last private tab triggers `DownloadEngine.clearPrivateFinishedEntries()` (`MainActivity.java:1173`) | **Handled Safely** (in-memory records and notifications cleared) |

#### Conclusion
**Fix Verified** - Downloads from incognito tabs function normally during the session without leaking URLs, referrers, or filenames into persistent disk history or post-incognito UI.

### Unbounded File Staging & Missing Context Path Guard
#### Summary
| Field | Value |
|---|---|
| Issue Type | Unbounded Cache Stream Exhaustion and Local File Guard Hardening |
| Impact | Medium |
| Affected File | `app/src/main/java/com/spoongecko/browser/FilePicker.java:1988` |
| Test Scenario | Hostile `content://` provider streaming >512 MB of endless bytes or a `file://` URI evaluated without a `Context` reference or through a symlink. |

#### How It Was Fixed
Enforced a 512 MB cap (`MAX_STAGED_FILE_BYTES`) inside `FilePicker.copyStream`, failed closed in `isRestrictedLocalFile` when `context == null`, removed unused null-context `openBestStream` overloads, and opened the canonicalized regular file directly in `copyLocalFileToCache`.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | Endless stream or restricted `file://` URI enters `FilePicker.writeStreamToCache` or `copyLocalFileToCache` (`FilePicker.java:2054, 2568`) | Reaches staging checks |
| 2 | `isRestrictedLocalFile` rejects null `Context` or restricted canonical targets; `copyStream` tracks cumulative byte count | Exceeding `MAX_STAGED_FILE_BYTES` throws `IOException` |
| 3 | Catch block invokes `deleteRecursively(dir)` to remove partial temp files | **Handled Safely** |

#### Conclusion
**Fix Verified** - Upload stream staging cannot exhaust internal app storage via unbounded reads or bypass app-private directory restrictions via null-context helpers or symlinked local paths.
