Zealot Tracker (Minecraft 26.2, Fabric)

BUILD: install JDK 25, open a terminal in this folder, then run
  Windows:    gradlew.bat build
  Mac/Linux:  ./gradlew build
The mod is build/libs/zealot-tracker-1.0.0.jar

INSTALL: install Fabric Loader for 26.2, put the jar and Fabric API in your mods folder.

COMMANDS
  /zt reset           reset session (pity is kept)
  /zt pity <n>        set pity to match the in-game /pity menu
  /zt pitymax <n>     change the threshold (default 400)
  /zt move <x> <y>    move the overlay
  /zt hud             show/hide overlay
  /zt force           track even if the area is not detected

LIMITS
  - Kills need at least one Final Destination piece; they come from its Enderman kill counter,
    so other endermen killed in the zone count too.
  - Profit is items only (no mob coins), at bazaar instant-sell price before tax.
  - Items dropped and picked up again are counted twice.
