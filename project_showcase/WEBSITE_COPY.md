# Landing Page Copy

## Hero

### Headline

**Downloads with a control room.**

### Subheadline

xDM is a native Android download manager built for visible progress, safe transfers and recoverable work.

### Primary button

`Watch the trailer`

### Secondary button

`Explore the architecture`

## Feature section

### Inspect before you transfer

Probe a URL and see what the server actually offers: final destination, content type, filename, size and range support.

### Use the right transfer strategy

Ranged resources can use bounded parallel workers. Servers that do not support ranges use a safe sequential stream.

### Keep control of the work

Pause, resume and cancel downloads without making the Activity responsible for the entire transfer lifetime.

### Recover real progress

Checkpoints preserve low-level progress and resource validators help prevent unsafe resume after a resource changes.

### Publish the file properly

xDM separates transfer completion from Android storage publication and verifies the copied destination before finalizing it.

## Technical section

### Native where it matters

The interface is Kotlin and Jetpack Compose. The transfer engine is Rust, connected through JNI. Tokio and Reqwest handle asynchronous HTTP work, while Android owns the service lifecycle, notifications and MediaStore publication.

### Built around direct resources

xDM is extension-agnostic. Documents, archives, images, audio, video, installers and datasets are handled as resources. The engine does not assume that a file is valid because a URL ends in a particular extension.

## Alpha note

xDM is an active alpha project. Direct HTTP/HTTPS transfer behavior has host-side coverage. Android build and device verification are still part of the release process. Platform page resolvers, persistent queue/history and adaptive media assembly are future work.

## FAQ

### Does xDM download any website page?

No. xDM is designed for direct HTTP/HTTPS resources. A normal webpage is not automatically treated as a media file.

### Does xDM support YouTube or social media URLs?

The current build does not resolve platform pages into media resources. It deliberately reports that limitation instead of pretending the page itself is the video file.

### Does it support parallel downloads?

Yes, when the server advertises and correctly honors byte ranges. Otherwise it falls back to a sequential stream.

### Can I pause and resume?

The Rust engine has pause/resume and checkpoint logic. Android service and device behavior still need release verification.

### Is xDM open source?

The repository license is All Rights Reserved. Refer to `LICENSE` for the project’s current usage terms.

