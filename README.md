# NeoGGTU

NeoGGTU 1.1.0 is a client-side Fabric mod for Minecraft Java Edition 26.3. It renders the world at a lower resolution, reconstructs the image at full resolution, and can generate intermediate frames.

Install [Fabric Loader](https://fabricmc.net/use/installer/), [Fabric API](https://modrinth.com/mod/fabric-api), and [Cloth Config](https://modrinth.com/mod/cloth-config) for Minecraft 26.3. Mod Menu and Iris are optional.

## Building from source

Install JDK 25 and set `JAVA_HOME` to its installation directory. The first build requires an internet connection.

On Windows, run the following command in PowerShell.

```powershell
.\gradlew.bat build
```

On Linux or macOS, run the following command.

```sh
sh ./gradlew build
```

The build produces `NeoGGTU-1.1.0+mc26.3.jar` and a sources JAR in `build/libs/`.

## License

Copyright © 2026 NeoGGTU.

This version of NeoGGTU is licensed under the GNU General Public License, version 3 (`GPL-3.0-only`). See [LICENSE](LICENSE) for the full text and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for third-party notices.
