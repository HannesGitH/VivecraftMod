# Vivecraft with a Mac streaming backend (fork)

> [!WARNING]
> **This project is heavily AI-assisted.** Nearly all of the code and documentation here was written by an AI
> coding assistant (Claude), with a human testing it and steering. It is an experiment that works on one setup
> (M4 Pro Mac, Quest 3S, Minecraft 26.3 on NeoForge). Expect rough edges, and review the code before you rely on it.

This fork adds a VR backend for macOS that streams to a Quest headset over USB-C (or Wi-Fi) instead of using SteamVR,
which doesn't exist on macOS. The Quest app and the streaming library are in
[HannesGitH/macvr-stream](https://github.com/HannesGitH/macvr-stream), with setup instructions.
The backend is in `common/src/main/java/org/vivecraft/client_vr/provider/macstream/`. This is not an official Vivecraft
project; please don't report issues with it to the Vivecraft team.

---

# Vivecraft Mod (of Vivecraft fabric)
A port of [Vivecraft](https://www.vivecraft.org) to Fabric/Quilt and back to Forge/Neoforge.\
This is an official continuation of the project, using mixin's instead of patches.\
This means we could use a multiloader setup to develop on Fabric, Forge, Neoforge and Quilt at the same time.\
It also removed Optifine as a dependency, so mod compatibility *should* be better as well.

Curseforge: [![DOWNLOAD](https://cf.way2muchnoise.eu/title/667903.svg)](https://www.curseforge.com/minecraft/mc-mods/vivecraft)\
Modrinth: [![Modrinth](https://img.shields.io/modrinth/dt/vivecraft)](https://modrinth.com/mod/vivecraft)

Since this version no longer ships with Optifine, we recommend you use Sodium (and the rest of the family) on Fabric/Quilt/Neoforge (and the unofficial ports on Forge) to maximize performance. For shaders you can use Iris on Fabric/Quilt/Neoforge (and the unofficial ports on Forge).
If you want, you can still use Optifine though. There is built in compatibility for it.

## Mod compatibility
Mod compatibility is important to us. If you find any issues, don't be afraid to open an issue. Be sure to check if it isn't already known though, so we don't have duplicates.

## Current status
- [x] Loaded in game
- [x] Moving in game
- [x] Playable (with some bugs and missing features)
- [x] Fully playable
- [x] Sodium support
- [X] Iris support
- [X] In game VR switching
- [X] API, details [here](https://github.com/Vivecraft/VivecraftMod/wiki/Mod-API)
- [ ] OpenXR support

[Vivecraft Discord server](https://discord.gg/2x3QCk8qa9)\
[Development Discord server](https://discord.gg/jYyyv7zhSW)
