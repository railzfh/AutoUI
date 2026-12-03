# Alpha.16 Implementation Plan

**Goal:** Manage multiple persistent item lines, connect capability devices, and share canvas blueprints.

**Architecture:** The server owns selection, line IDs, and round-robin execution. The existing adapter resolves world devices and the existing codecs handle filters and blueprints. Client layouts are keyed by stable line IDs.

**Tech Stack:** Java 21, Minecraft 1.21.1, NeoForge, Gradle, JUnit, GameTest.

**Spec:** [Alpha.16 acceptance](../../PRD.md#alpha16-验收切片) and [ADR-013](../../DECISIONS.md#adr-013分离产线的界面选择与服务端调度).

## Work in this checkout

- [x] Exercise old flat NBT, line management and round-robin execution in `LiveLineGameTests`. Introduce `LiveLineData.PlayerLines` with stable IDs, active selection, and an independent runtime scheduling cursor. Bind relay ownership to the same line ID.
- [x] Exercise barrel/double chest access, blast furnace recipe and fuel isolation, and filter conservation. Connect `LiveLineService` to `UniversalDeviceAdapter`, persist the expected block ID, faces and filter, and add read-only telemetry and dynamic relay readings. Reject a replacement machine before querying capabilities.
- [x] Extend `LiveLineNetwork` to v10 with current selection, telemetry, and filter. Guard edits with the expected line when the client has a selection. Wire both screens, scope layout files by line ID, and use `WorkflowBlueprint` to copy or validate and paste.
- [x] Update English and Chinese assets, regenerate the CJK subset, and run `test --rerun-tasks build runGameTestServer` with the provided local Maven cache and init script.

## Verification

The requested Gradle 8.12.1 offline command passed on 2026-12-03: 41 JUnit tests (including `ChineseFontTest`) and 20 required NeoForge GameTests. The original 39 JUnit and 11 GameTest cases remain covered. The added tests cover legacy layout reuse, blueprint topology and strict parsing in the game runtime, line management and scheduling quota, cross-dimension respawn, capability access and telemetry, and item conservation with filters and large inventories.

The automated verification uses vanilla devices and registered capability fixtures. Manual Minecraft client and specific third-party mod checks are separate acceptance work.
