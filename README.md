# Kotlin for Eclipse IDE (community fork)

Kotlin language support for the Eclipse IDE, kept working with recent Eclipse, Java and Kotlin versions.

This is an unofficial community fork. It is **not** affiliated with, endorsed or supported by JetBrains,
the Kotlin Foundation or the Eclipse Foundation.

## Requirements

| | |
|---|---|
| Eclipse IDE | 2026-12 (4.42) |
| Java running Eclipse | 25 or newer |
| Bundled Kotlin compiler | 2.3.21 |
| Required plug-ins | JDT and Maven integration (m2e), included in "Eclipse IDE for Java / Enterprise Java Developers" |

Tested on macOS and Windows. Not tested on Linux.

## Install

1. In Eclipse open **Help > Install New Software...**
2. Add the update site `https://kaban77.github.io/kotlin-eclipse/`
3. Select **Kotlin for Eclipse IDE (community fork)** and finish the wizard. The plug-in is not signed, so Eclipse asks
   whether to trust it.
4. Restart Eclipse.

Without the update site, download `kotlin-eclipse-plugin.zip` from the releases and add it with **Add... > Archive...**

Remove other Kotlin plug-ins for Eclipse first: this fork uses the same plug-in ids and replaces them.

## Features

- Editor: highlighting, completion as you type, quick fixes, KDoc hover and generation, outline, formatting
- Navigation: Open Declaration, Open Implementation (with a hierarchy popup), Open Super Implementation, implementation
  markers, also for library sources
- Refactoring: rename classes, functions, properties and packages in Kotlin and Java code
- Maven projects with compiler plug-ins (all-open, no-arg, Spring, JPA)
- Running and debugging applications and JUnit tests

Gradle support is a separate feature and has not been tested with Eclipse 2026-12.

## Privacy

The plug-in collects and sends no data. Update checks of the original plug-in, which sent the operating system, versions
and an installation id to JetBrains, are removed. Updates are found by the usual **Help > Check for Updates**.
Eclipse itself, Maven and Gradle may download dependencies as configured in your projects.

## Build from source

JDK 17, JDK 25 and Maven 3.9 are needed. First download the libraries of the bundled compiler (once, it takes a while;
Gradle needs JDK 17 in `JAVA_HOME`):

```bash
cd kotlin-bundled-compiler && ./gradlew getBundled
```

Then build with JDK 25:

```bash
mvn clean package
```

The update site is created in `kotlin-eclipse-p2updatesite/target/repository`, and the same as an archive in
`kotlin-eclipse-p2updatesite/target/kotlin-eclipse-plugin.zip`.

See [developer documentation](docs/dev-documentation.md) and [how to publish a version](publish-new-version.md).

## Issues

Report problems at <https://github.com/Kaban77/kotlin-eclipse/issues>. Please attach the Eclipse version and the error
from `<workspace>/.metadata/.log`.

## Origin and license

Based on [JetBrains/kotlin-eclipse](https://github.com/JetBrains/kotlin-eclipse) and its fork
[bvfalcon/kotlin-eclipse-2024](https://github.com/bvfalcon/kotlin-eclipse-2024). Licensed under the
[Apache License 2.0](LICENSE), see also [NOTICE](NOTICE).

Kotlin is a trademark of the Kotlin Foundation. Eclipse and Eclipse IDE are trademarks of Eclipse Foundation AISBL.
