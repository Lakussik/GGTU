# NeoGGTU

NeoGGTU 1.1.0 — клиентский мод для Minecraft Java Edition 26.3 и Fabric. Он рендерит мир в пониженном разрешении, восстанавливает кадр до полного разрешения и может генерировать промежуточные кадры.

Для запуска нужны [Fabric Loader](https://fabricmc.net/use/installer/), [Fabric API](https://modrinth.com/mod/fabric-api) и [Cloth Config](https://modrinth.com/mod/cloth-config) для Minecraft 26.3. Mod Menu и Iris поддерживаются опционально.

## Сборка

Установите JDK 25 и укажите его в `JAVA_HOME`. Для первой сборки нужен доступ к интернету.

На Windows выполните в PowerShell:

```powershell
.\gradlew.bat build
```

На Linux или macOS:

```sh
sh ./gradlew build
```

Готовый мод `NeoGGTU-1.1.0+mc26.3.jar` и архив исходников создаются в `build/libs/`.

## Лицензия

Copyright © 2026 NeoGGTU.

Код этой версии NeoGGTU распространяется на условиях GNU General Public License версии 3 (`GPL-3.0-only`). Полный текст находится в [LICENSE](LICENSE). Уведомления о сторонних материалах находятся в [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
