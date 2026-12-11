# NicePrint Android

NicePrint Android is a standalone Android port of [NicePrint for Windows](https://github.com/topgun1111/NicePrint). The goal is the same classic print workspace and the same printed result from the same job. Match the Windows interface on wide screens and adapt the same controls to narrow touch screens.

**Status:** Android 0.3 adds an in-app print picker for Wi-Fi printers and PCShare’s Windows Print service. Closing the editor clears the active job and its temporary copies.

## Build the working copy

Use JDK 17 and the Android SDK with platform 35. Run `./gradlew testDebugUnitTest lintDebug assembleDebug` from the repository root. The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. It uses a separate package identifier for testing. On Windows run `gradlew.bat` with the same tasks.

The first copy uses Kotlin and Android Views with a custom paper canvas. This keeps the classic controls and print workspace lightweight. Try PDF and image import, 2-up or custom duplex, long-press on a page, and **Save as PDF**. Recent Prints is in the main menu. The copies setting applies to PDF export and native print jobs.

### Fitting photos on a sheet

With **2 up** and **Orientation → Auto**, NicePrint checks both paper orientations and both arrangements. It chooses the fit with the greatest image coverage, keeps the whole photo visible, and favors upright photos when the fit is equal. Use **2 across** or **2 stacked** to pin the arrangement. Multi-up layouts can turn a photo by 90° when it gains space. A manual photo rotation takes precedence. Tap a photo (or open a single-image side) and use the left/right rotation buttons above the preview. Each click turns the visible image by 90° without automatically changing the sheet arrangement. The same rotation is used in printed and exported output. Four arrows below the preview swap images rather than nudging them. Left/right swap adjacent images on the current side. Up/down swap vertical neighbors first, or exchange with the corresponding column on the previous/next printed side if there is no vertical neighbor. The preview follows the moved image. Unavailable swaps are disabled. Drag the image to adjust its position within a slot. The Fill button toggles between stretching the selected image to its full printable slot (aspect ratio can change) and restoring its previous size, placement, and rotation state. The label changes to Restore while filled. Long-press resets custom sizing. The restore state is saved with editable Android snapshots. Manual placement and stretching do not rearrange the sheet.

### Editor toolbar

The top toolbar contains only the primary editing shortcuts: menu, print, export, add files, previous/next side, rotate paper, fit whole paper, snapshot manager, and printer maintenance. Pinch gestures and Ctrl+mouse wheel still zoom the editor. Layout and paper orientation remain in the Layout panel; print queue and update checking remain in the main menu. Image rotation and reordering stay beside the preview.

### Snapshot manager

Open the gallery icon or Menu → Snapshot manager to browse every saved job, newest first, with large asynchronously loaded covers. Tap a job to inspect each printed side in HD (1800 pixels on the long edge), pinch to zoom, reopen for editing/reprinting, export the compatible `.niceprint` file, or explicitly delete that snapshot. New snapshots include an HD first-side cover and original print slot geometry; older snapshots are regenerated from their stored sources. Other sides render on demand. All successful print submissions and PDF exports retain editable snapshots in internal storage `Documents/NicePrint` once folder access is granted. On first launch after updating, select Documents or Documents/NicePrint in the Android folder picker; NicePrint creates its subfolder if needed. Existing private snapshots are copied, SHA-256 verified, then removed from private storage only after verification. New snapshots use the same safe staging/migration path. If permission is denied, revoked, storage is full, or copying fails, private snapshots remain available and can be migrated later through Menu → Snapshot storage folder or the gallery Folder button. Public snapshots remain after uninstall, but the folder grant must be renewed after reinstall. No broad storage permission, automatic age/count deletion, or physical printer completion guarantee.

### Printing and snapshots

- Tap **Print** for the PCShare-style unified destination picker. Windows printers are grouped by PC with individual buttons, direct Wi-Fi printers have their own group, and PCShare phone printers use `/p/wifiprinters` and `/p/ipp`. NicePrint has its own PC Print discovery service and persistent address cache. It probes remembered PC hosts and peer-advertised addresses directly, scans the connected LAN, and optionally imports existing PCShare discovery addresses over localhost when available. It works independently of PCShare after learning addresses, never listens on PCShare ports or sweeps the tailnet, and supports removing offline entries. A previously unknown tailnet-only PC needs a learned or manually entered address. Manual IP entry remains available. The native NicePrint layout and confirmation are retained. **Find Wi-Fi printers** uses DNS-SD and falls back to IPP probing on the connected private Wi-Fi or Ethernet subnet. A local IPv4 address or an IPP/IPPS URL also works. Direct printing uses PDF or PWG Raster. JPEG-only printers support one-sided output. Direct printer capabilities determine available paper, trays, margins, and duplex.
- **Find Windows PC Print** discovers the existing PCShare `pcprint.py` service on port 8799. Run the service on your Windows PC, then select one of its Windows printers. For Tailscale, enter the PC’s Tailscale IPv4 address. NicePrint passes its final PDF at actual size, along with the hardware copies, duplex and optional tray settings. The app can show the PC queue and activity log and cancel a waiting job.
- **Enable NicePrint printer** exposes NicePrint in Android’s system print dialog for **other apps**. Select it there to send pages into the editor. Printing those pages from NicePrint itself uses its own picker.
- **Close editor** or Back clears the active job and temporary imported copies. Switching apps leaves the open editor alone. If Android kills the process, stale editor copies are cleaned next time NicePrint opens. Originals and saved **Recent Prints** snapshots remain available. Android Files exposes the saved snapshots with thumbnails.

The PC bridge follows the print protocol in [PCShare](https://github.com/topgun1111/pcshare/tree/c0cbe83) and reuses the service already installed on Windows. The emulator checks a compatible local fixture. Physical output still needs testing with the target Windows PC and printer.

### Release maintenance

The **Release Android APK** workflow automatically publishes a signed stable APK and its SHA-256 checksum after a successful Android CI run for a push to main. It increments the latest stable version (for example 0.3.3 → 0.3.4), skips already released or superseded commits, and builds the exact tested commit. Manual dispatch remains available with an optional version override; leave the version blank to increment automatically. It checks the permanent signer against the prior stable release. Stable APKs install separately from the original debug package. The update button checks the release, APK checksum, version, app ID, and signing certificate before invoking Android’s installer.

For initial signing only, put a short-lived fine-grained GitHub token scoped to this repository with **Secrets: Read and write** in the repository secret `NICEPRINT_PROVISION_TOKEN`. Run the release workflow from `main` with provisioning enabled. The workflow generates the key in GitHub Actions, stores `NICEPRINT_SIGNING_BUNDLE`, and removes the one-time secret. Later releases use the stored bundle with provisioning disabled. Keep the bundle for the life of this application ID.

The Android CI workflow covers layout and IPP protocol tests, lint, debug compilation, and an emulator smoke test for the workspace, preview colors, exported PDF, editor cleanup, snapshot and capture handling, and PC Print protocol.

**Windows baseline:** [`768e1794`, preview 0.1.39](https://github.com/topgun1111/NicePrint/tree/768e179490f803f1e1d3ff8cb07c3c44418caeee). This includes editable snapshots, embedded thumbnails, and faster wheel navigation.

## Architecture

Use Kotlin and Android Views for the initial app and plain Kotlin for the layout rules. Port the behavior from the Windows core using shared test fixtures. The existing WinUI workspace, Windows spooler, and MSIX installer are tightly bound to Windows. Kotlin keeps the Android print, storage, and lifecycle integration native. The first copy keeps the layout rules free of Android dependencies while using a single app module. Standard builds and tests use GitHub Actions, with no backend or recurring service required.

| Layer | Windows reference | Android implementation |
| --- | --- | --- |
| Page model and sheet planning | `PageWorkspace.cs`, `SheetLayout.cs`, `PagePlacement.cs`, `PrintGeometry.cs` | Stable page IDs, immutable job state, and a deterministic sheet plan in physical units. Carry over layout ordering, grid choices, normalized placement, and front/back pairing. |
| Document intake and workspace | `PreviewDocument.cs`, `CaptureInbox.cs`, `VirtualPrinterTask.cs` | System file picker, Open with, single and multiple Share to NicePrint, and a durable incoming-job queue. Stage local copies before adding pages and isolate failed imports. Add system virtual-printer capture in a later slice. |
| Rendering and export | `SheetRenderer.cs`, `PageThumbnail.cs` | Native PDF and image decoding with bounded caches. Use the same placement and compositing rules for the preview, sheet PNG, snapshot cover, PDF export, and print. Keep preview resolution separate from output resolution. |
| Workspace and interaction | `PreviewWindow.Classic.cs`, `PreviewWindow.Resize.cs`, `SideWheelNavigator.cs` | Classic Android controls and a custom paper canvas using the Windows palette, spacing, toolbar and tabs as the reference. Support touch plus mouse, wheel, and keyboard. |
| Printing and printer controls | `PhysicalPrinter.cs`, `PreviewWindow.PrinterUi.cs` | Android print adapter plus a printer capability interface. Android system print and direct PDF or PWG Raster over IPP. Read printer-reported trays and expose available web controls. |
| Snapshots and settings | `PrintSnapshot.cs`, `PreviewWindow.Snapshots.cs`, Windows thumbnail provider | Read and write the Windows version 1 archive. Add a thumbnail history, Open with, export to user-selected storage, and settings for the last layout and supported output choices. |
| Distribution | Windows preview workflow and updater | Android-only CI, emulator smoke tests, and signed APK releases once release setup is authorized. Keep one application ID and signing key for upgrades. |

## Delivery order

### 1. Capture the desktop reference and port the layout rules

- Capture Windows reference screenshots at known DPI for the empty workspace, imported job, each tab, mixed duplex layout, zoom, page context menu, resize handles, and snapshots. Use the colors and hierarchy in `PreviewWindow.Classic.cs` as the initial specification. Use NicePrint's own printer artwork and Android-appropriate vector equivalents for toolbar glyphs.
- Port 1/2/4/8-up, fixed 2 across and 2 stacked, booklet, bypass, 2+1, 1+2, and independent 1–4 by 1–4 front and back grids. Preserve automatic orientation, shared orientation across the two sides of a sheet, short-edge booklet flipping, padding, and printable margins. Preserve rules for enlargement, borders, page tags, grayscale, lightening, and notes.
- Run the same numbered fixture cases on Windows and Android. Check page order, blank slots, orientation, slot rectangles and clipping. An eight-page 2+1 job must produce 1–2 / 3, 4–5 / 6, 7–8 / blank. Test ties in auto orientation, mixed source sizes, and paper size changes.

### 2. Deliver a working import-to-preview slice

- Import multiple PDF, PNG, JPEG, and BMP files from the picker or Android sharing. Keep the active workspace open and append files in order. Keep the current side, zoom, selection, and pending note across folding or rotation while the editor is open. Queue new imports while an edit or print is in progress.
- Build the gray toolbar with the same icon order, Layout / Jobs / Notes tabs, white paper on the gray background, and status strip. On a tablet or unfolded foldable use the left sidebar and paper side by side wherever the window fits. On the cover screen keep the paper readable and reveal the same sidebar controls in a collapsible panel. Keep touch hit areas large enough without visually enlarging every icon.
- Render a printable side at a time. Keep the visible side on screen while the requested side loads. Prefetch adjacent sides, skip rendering intermediate requests during fast navigation, and cancel obsolete jobs. Use next/previous actions and swipes when fitted, preserve pan and pinch at higher zoom, and support wheel navigation and modifier-wheel zoom with a mouse.
- Verify file order and thumbnail generation, repeated imports, a corrupt document alongside valid files, and smooth navigation on a large job.

### 3. Match editing and exports

- Select pages on paper or in Jobs. Implement reorder across documents, duplicate, remove and undo, printed notes, and per-page quarter turns. Map right-click to long-press and retain right-click support on desktop-style Android input. Directional commands swap the nearest occupied slot on the same printed side.
- Port drag-to-move, eight resize handles, fill selected page, fill this side, and reset. Store edits relative to the page's slot and preserve them through supported reorder and layout changes. Keep global paper rotation separate from selected-page rotation. Preserve bypass behavior.
- Export the visible sheet as PNG and the whole laid-out job as PDF. Preserve the final side sequence, paper dimensions, margins, and edits, including repeated copies in explicit PDF export. Verify preview and exported output against shared Windows fixtures. Keep render and write off the UI thread and handle canceled exports.

### 4. Deliver editable snapshots and print history

- Write the Windows version 1 ZIP layout with `job.json`, embedded source files, page order, notes, placement, rotation, paper and layout settings. Keep compatible enum values and measurements. Write the optional `thumbnail.bmp` as the first stored entry for Windows Explorer compatibility. Read older snapshots without thumbnails and generate their covers locally.
- Save the exact submitted or exported job, including print settings NicePrint can observe. Track submission separately from confirmed completion. Opening a job on another platform keeps its layout and offers a valid local destination if the stored printer or tray is unavailable.
- Open `.niceprint` files from Files and sharing where the originating provider delivers a matching file type. Provide a Recent Prints grid with reliable covers. Evaluate a DocumentsProvider for NicePrint-managed snapshots so compatible system file pickers can show covers. Generic file managers decide whether to display thumbnails for that file type.
- Test Windows-to-Android and Android-to-Windows reopen and reprint, older and corrupt archives, and canceled provider writes. Stage archive writes so a failed save leaves a usable copy of the job.

### 5. Integrate Android printing and virtual capture

- Start with Android's print dialog using `PrintManager` and `PrintDocumentAdapter`. Handle repeated layout calls, requested output page ranges, cancellation, media dimensions, margins, color and supported duplex settings. Let the system handle physical copy counts so copies are applied once. Preserve the job for repeat printing. Test how a service handles a job mixing portrait and landscape sheets and document any fallback before claiming exact output.
- In an early emulator spike, prove a user-enabled `PrintService` can appear as **NicePrint**, receive a job from another app, and store it durably. Complete the inbound system job after successful local capture. Queue incoming jobs and open the workspace from a notification when Android restricts background launches. Prevent NicePrint from capturing its own outbound job where destination information permits it and provide a clear recovery path.
- Add job status and available cancel controls for jobs NicePrint submits. Check vendor print service or IPP support for paper trays, printer preferences, maintenance, and queue shortcuts. Remember supported per-printer choices without making unsupported settings appear functional. Where supported, expose vendor maintenance and richer queues through app or printer interface links.
- Verify Save as PDF in the emulator, then run physical tests on the Brother DCP-T830DW or the actual target printer. Check A4 scaling, exact placement, portrait/landscape, both flip edges, booklet folding, tray selection where exposed, and queue states.

### 6. Build, test, and release from GitHub

- Run lint, layout fixtures, API-level checks, and emulator smoke tests on pull requests. Add visual comparison checks for compact and expanded widths. Verify touch and fold/unfold on a real foldable and printer output on real hardware separately.
- Use a stable APK signing key and application ID. When release setup is authorized, publish APKs, checksums and a changelog through GitHub Releases with a monotonic version code and commit in the display version. Keep user downloads on Releases.
- Port the update button after the first signed release. Show version, changelog, and download status. Verify checksum and APK signing identity, preserve active work, and use Android's user-approved installation flow.

## Official Android references

- [Adaptive layouts and window sizes](https://developer.android.com/develop/adaptive-apps/guides/get-started-with-adaptive-apps)
- [Printing custom documents](https://developer.android.com/training/printing/custom-docs)
- [Print attributes API](https://developer.android.com/reference/android/print/PrintAttributes.Builder)
- [Print service API](https://developer.android.com/reference/android/printservice/PrintService)
- [Storage Access Framework](https://developer.android.com/training/data-storage/shared/documents-files)
- [DocumentsProvider API](https://developer.android.com/reference/android/provider/DocumentsProvider)
- [Background activity restrictions](https://developer.android.com/develop/background-work/background-tasks/bal)
