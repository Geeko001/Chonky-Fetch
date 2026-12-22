# Continuation Guide

## First checks for the next engineer

1. Read `XDM_CODEX_HANDOFF.md` and `XDM_ENGINEERING_LOG.md`.
2. Run `git status --short --branch`.
3. Preserve all existing unstaged changes.
4. Read this `project_showcase/` folder before changing architecture.
5. Run the Rust host checks.
6. Do not install Android tooling unless the user explicitly changes the environment restriction.
7. Do not stage, commit or push without explicit authorization.

## Current safest next engineering milestone

Build the Kotlin-owned persistent queue/history and reconciliation layer after reviewing the existing Rust record model. Keep platform resolvers separate until legitimate access prerequisites are available.

## If implementing a platform adapter

Require all of the following before calling it functional:

- documented official access method;
- secure credential configuration;
- authorized test account/resource;
- real resolver response;
- metadata and format model;
- selection UI;
- transfer handoff;
- expiry handling;
- failure handling;
- tests that do not leak credentials.

## If preparing a release

Do not mark Android functionality device-verified from host Rust tests. Record the exact phone/emulator model, Android version, APK build, test URL class and result.

