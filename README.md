# WorldPainter (unofficial fork)

> **This is a modified version of [WorldPainter](https://github.com/Captain-Chaos/WorldPainter)**, originally created by Captain-Chaos (pepsoft.org). It has been modified since December 2026. This fork is not affiliated with or supported by the original author: please do not report issues with this version to the original project.

WorldPainter is an interactive map generator for Minecraft. It allows you to "paint" landscapes using similar tools as a regular paint program. Sculpt and mould the terrain, paint materials, trees, snow and ice, etc. onto it, and much more.

## What is different

- Removed the dependency on JIDE Software, which required a commercial licence.
- Improved user interface: terrain buttons are grouped into collapsible sections and adapt to the panel width.
- Added new terrains: wool, concrete...
- Added a new mixed material mode: Voronoi.

## Distributing

WorldPainter is open source software, licensed under the GPL version 3. This means that if you distribute it, original or in modified form, you must also distribute it (including your changes) as open source under the GPL version 3 (or later). See the [LICENSE](LICENSE) file for details.

## Building

WorldPainter is a Maven project and easy to build from the command line with Maven, or using your favourite IDE. However there are some missing dependencies which are not in Maven Central which you will have to install locally first. See the [BUILDING](BUILDING.md) file for details.

