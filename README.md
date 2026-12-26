# GamemodeSwitcher

Switch between Survival, Creative, Adventure, and Spectator with gestures, `/gsw menu`, or `/gsw set <mode>`.

Requires **Minecraft 26.1–26.4.1** (including patch releases) and **Java 25 or newer**. Targets Spigot, Paper, Purpur, Leaf, Folia, and Canvas.

Run `/gsw` for help. Configuration and installed translations reload automatically. First startup downloads runtime libraries; VolmLib is included and needs no separate installation.

[Wiki](https://docs.volmitsoftware.com/gamemodeswitcher) · [Support](https://volmitsoftware.com/discord)

## Build

```bash
git clone https://github.com/VolmitSoftware/GamemodeSwitcher.git
cd GamemodeSwitcher
./gradlew build
```

A `VolmLib` checkout beside this folder is used when its `volmLibVersion` is the same as in `gradle.properties` here; another version stops the build. `-PuseLocalVolmLib=false` takes the published VolmLib.

Use JDK 25 and `.\gradlew.bat build` on Windows. Output: `build/libs/` and `../BUILDS/GamemodeSwitcher.jar`.
