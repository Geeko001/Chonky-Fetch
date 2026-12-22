# Source Integration Plan

## General rule

Source integrations must resolve a page URL through a legitimate, authorized interface and return real resource options to the generic transfer engine. URL recognition alone is not support.

## Resolver responsibilities

A resolver should provide, where available: source/platform identity, title, thumbnail, duration, format and codec, width and height, audio/video availability, estimated size, resolved resource URL, required request metadata, expiration time and authorization/failure details.

## YouTube

Current status: blocked. Do not scrape watch pages or reverse-engineer undocumented media endpoints. An implementation requires an approved, policy-compliant access arrangement and written permission for audiovisual downloading/storage if applicable.

## Facebook

Potential official path: Meta Graph API for authorized Page/User/video resources. Requirements include an app, access-token handling, appropriate permissions and test media the user is authorized to access.

## Instagram

Potential official path: Meta Instagram API for eligible authorized accounts and media. Requirements include app configuration, eligible account type, permissions, OAuth and authorized test media.

## X

Potential official path: X API post lookup with media expansion and authorized OAuth access. Requirements include developer entitlement, scopes, rate-limit handling and an authorized test post.

## Adapter design target

```text
SourceAdapterRegistry
    -> adapter.canHandle(url)
    -> adapter.resolve(url, authorized context)
    -> MediaDescriptor(title, formats, expiry, request metadata)
    -> user selects a real format
    -> transfer coordinator creates a Rust job
```

## Security rules

- Never embed tokens in source.
- Never print Authorization headers or cookies.
- Never silently harvest browser sessions.
- Store only the minimum credential material needed.
- Redact URLs with signed query parameters in logs.
- Re-resolve expired resources instead of retrying them forever.

