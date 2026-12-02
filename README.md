# Undercooked — CMPE 436 Term Project

A 2D multiplayer cooperative cooking game built for **Boğaziçi University CMPE 436: Concurrent and Distributed Programming** (Fall 2026–2027).

<p align="center">
  <img src="docs/images/gameplay-iphone-se.png" alt="Undercooked gameplay on iPhone SE" width="100%" />
</p>

> *Real-time 1–4 player cooperative kitchen (12×8 top-down grid) rendered with React Native Skia — featuring a bounded timed order board, contested stoves & chopping boards, a finite 4-plate pool with an asynchronous dishwasher, and a plain-Java raw TCP backend with hand-rolled concurrency primitives.*

- **Backend (`server/`)**: Plain Java 21 raw TCP server (`java.net.ServerSocket`, `\n`-delimited JSON, explicit `Thread` per connection, zero frameworks, and zero `java.util.concurrent.*` in project code). Game concurrency uses locks, semaphores, bounded buffers, and monitors implemented following the course lectures.
- **Mobile Client (`mobile/`)**: Bare React Native (`@react-native-community/cli`, Android APK & iOS native builds) + TypeScript (`react-native-tcp-socket`, `@shopify/react-native-skia`, Reanimated, Gesture Handler, Zustand, React Navigation, `react-native-sound`).
- **Infrastructure (`infra/terraform/`)**: Single GCP Compute Engine VM managed via Terraform (`project-72f15835-9e20-4691-877`).

## Quick Start

### 1. Java TCP Server & Concurrency Stress Tests
```bash
cd server
make test          # Checks for java.util.concurrent imports and runs all 7 test suites
make jar           # Builds dist/undercooked-server.jar
make run           # Starts TCP server on port 6789
# Live classroom demo with concurrency event logging:
java -jar dist/undercooked-server.jar 6789 --log-concurrency
```

### 2. Deploy Single VM to GCP (Terraform)

Run this from the repository root with JDK 21, Terraform, the Google Cloud CLI, Python 3, and Google Cloud application default credentials.

```bash
./infra/scripts/deploy.sh
```

The script tests and builds the server, reuses the `undercooked-static-ip` reservation, applies Terraform, uploads the JAR and checks for a TCP welcome message. It prints the IP and port for the mobile clients.

```bash
./infra/scripts/destroy.sh              # Removes the game VM and firewall and keeps the reserved IP
./infra/scripts/destroy.sh --release-ip # Also releases the address
```

Keeping the reservation lets later deploys use the same address. An unused reservation can still incur address charges. Releasing it can change the address shown by the next deployment.

### 3. Host a Shift on Your Local Network

On macOS or Linux with JDK 21, GNU Make, and Python 3, run these commands from the repository root.

```bash
./infra/scripts/local/deploy_local.sh
./infra/scripts/local/destroy_local.sh  # Stop the local server after the demo
```

The start script prints the host computer's current IPv4 address and TCP port `6789`. Enter both on every phone's Connect screen. Create a room and share its code for **Join by Code**. A room seats up to four chefs. Run the start script again to see the current address if the network changes. Set `UNDERCOOKED_INTERFACE` to select a specific network interface.

On eduroam, test from a second device using the app. A second laptop with the repository can run `./infra/scripts/local/check_local.sh HOST_IP` to verify the raw TCP welcome message. Campus network rules and the host firewall determine whether other devices can reach the host. If the local address is unreachable, everyone can switch to the VM at `35.198.138.6:6789` and create the room there.

### 4. Mobile Client (Bare React Native — Android APK & iOS)
```bash
cd mobile
npm install --legacy-peer-deps

# Android (Dev / Release APK for classmates)
npx react-native run-android
cd android && ./gradlew assembleRelease
# Output APK: mobile/android/app/build/outputs/apk/release/app-release.apk

# iOS (requires Xcode & CocoaPods)
cd ios && pod install && cd ..
npx react-native run-ios
```

For a signed iPhone Release build, run this from the repository root with the iPhone registered to the Xcode signing team.

```bash
xcodebuild -workspace mobile/ios/Undercooked.xcworkspace -scheme Undercooked \
  -configuration Release -destination 'generic/platform=iOS' \
  -derivedDataPath mobile/ios/build/device -allowProvisioningUpdates build
```

Device Hub can install `mobile/ios/build/device/Build/Products/Release-iphoneos/Undercooked.app` on the registered iPhone.

## Documentation
- [AGENTS.md](AGENTS.md) — Hard course constraints, local CMPE 436 slide references, and development guidelines.
- [GAME_DESIGN.md](GAME_DESIGN.md) — Rules, 12×8 kitchen layout, recipes, example multiplayer scenarios, tech stack, and wire protocol.
- [CONCURRENCY.md](CONCURRENCY.md) — Detailed register of all concurrency scenarios, CMPE 436 primitive mappings, deadlock-freedom proof, and verified stress tests.
- [EXECUTION_PLAN.md](EXECUTION_PLAN.md) — Monorepo structure and phased implementation roadmap.
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — Overall architecture and Mermaid sequence diagrams.
- [docs/presentation/index.html](docs/presentation/index.html) ([PDF](docs/presentation/undercooked-cmpe436-slides.pdf)) — CMPE 436 classroom presentation deck (game overview, raw TCP server/client code, hand-rolled concurrency deep dive, deadlock-freedom proof, and stress test results).
