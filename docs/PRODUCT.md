# Product identity

This document records a **baseline product vision** from repository state `4fb4d16d0a25a271e1dbc0cf34669290adcdc338` and the supplied development mission. Vision and proposed decision rules below are not evidence that those capabilities have been implemented or integrated. All source file and line references refer to that baseline commit.

## Identity today

This repository is a prototype Wear OS TCP client: a watch user enters a server IP, initiates a TCP connection to port 5555, sees one incoming line of text with an audio cue, and can send a short “OK” response (`app/src/main/res/layout/activity_main.xml:43-67`; `app/src/main/java/asilsenel/example/app/TcpClient.java:34,106-120,137-173`; `MainActivity.java:61-71`). It is a device-side communication demo, not yet a general communication platform. The configured standalone Wear OS app and watch-specific UI make the current delivery boundary explicit (`app/src/main/AndroidManifest.xml:6,18-28`; `app/src/main/res/layout/activity_main.xml:2-9`).

## Product direction

Baseline mission for the development program: evolve this Wear OS TCP prototype incrementally into a reliable, secure, testable communication foundation that can support multiple genuinely implemented communication configurations and make explainable choices among eligible configurations as conditions and application needs change. This describes intended work; it is not current integrated functionality. Keep existing TCP peer behavior as a compatibility baseline while its contract is verified and any evolution is versioned. Establish shared contracts before dependent implementations; this task documents the baseline and product identity and does not define those implementation contracts.

Longer-term baseline vision: provide a developer-oriented communication layer for heterogeneous devices and network conditions, with measured network intelligence, policy-based adaptation, and session-aware recovery where peer capabilities permit. Wearables can be one producer/client among others; the core should avoid depending on a particular watch UI, sensor, radio, OS, or use case. This is a direction from the supplied master mission, not a claim that those abstractions or capabilities exist today or are integrated in the repository.

## Users and value

The initial user is a developer or prototyper connecting a Wear OS device to a reachable TCP server for simple interactive messaging. The initial value is a small watch-side endpoint with direct text feedback. As the platform is built, the primary developer value should be a consistent communication API that exposes supported capabilities and connection state, and selects or recovers communication paths according to real measurements, application requirements, and peer support. Wearable telemetry, IoT integration, and desktop interoperability are plausible use cases only after their device, protocol, security, and peer behavior are implemented and tested.

## Product boundaries and claims

- **Current capability:** standalone Wear OS UI, manually entered host, TCP socket to port 5555, line-based text I/O, one simple OK reply, and bundled audio assets. See [BASELINE.md](BASELINE.md) for execution paths and defects.
- **Current mission scope:** preserve the known TCP use case while adding a small, testable architecture for alternative communication configurations, measurement, adaptation, recovery, security, and regression verification in dependency order. Selection should be limited to feasible configurations whose peer, hardware, permissions, delivery semantics, and security requirements are satisfied.
- **Not present today:** sensor capture or sensor streaming; additional transport or application protocols; peer capability discovery; network-quality measurement; adaptive selection; handover/session continuity; authentication or transport encryption; background service operation; desktop receiver; automated tests. The source tree contains no sensor API/data path or test source set at this baseline (`app/src/main/java/asilsenel/example/app/MainActivity.java`; `TcpClient.java`; manifest and `app/build.gradle`).
- **Outside claims:** do not describe this baseline as commercial-grade, production-ready, universally interoperable, certified for industrial use, or hard real-time. The mission’s industrial, edge, and heterogeneous-device ideas are opportunities for feasibility work, not current commitments. Do not claim market validation.
- **Brand:** retain the repository/app identity for now. README calls the project “WearOS TCP Client” (`README.md:1`), while the installed app label is the generic `app` (`app/src/main/res/values/strings.xml:2`). There is not enough evidence to rename the app or repository in this audit.

## Decision rules

1. Add a capability only with a real end-to-end implementation, a compatible peer strategy, explicit semantics, and test evidence; do not represent placeholders as supported protocols.
2. Keep device/sensor acquisition at platform edges and keep the communication core independent of Wear OS where practical. Sensor input is a future source, not a prerequisite to identifying today’s product.
3. Treat security and correctness constraints as eligibility gates for adaptation. Optimize only among configurations that meet the application’s delivery and peer requirements; explain decisions and fall back deterministically.
4. Prefer incremental changes in the existing Java/Android project. Revisit language, runtime, or broad platform expansion only when measured requirements justify the migration.
5. Separate the current working TCP convention from future protocol choices. Preserve it or introduce an explicit versioned transition after the actual peer contract is known.
