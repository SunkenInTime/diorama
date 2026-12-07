// An example plugin that drives every Diorama Bridge feature from one console command,
// /dioramaexample. The game tests drive a server through it; it's also the working example the
// server API docs point plugin authors to (docs/server-api.md). Never released.
plugins {
	java
}

group = "dev.diorama"
version = property("mod_version") as String
base.archivesName = "diorama-bridge-example"

repositories {
	maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/") { name = "Spigot" }
	mavenCentral()
}

dependencies {
	compileOnly("org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")
	compileOnly("org.jetbrains:annotations:24.1.0")
	// Compiled against, never bundled: the bridge plugin carries these classes.
	compileOnly(project(":bridge"))
}

tasks.withType<JavaCompile>().configureEach {
	options.release.set(17)
	options.encoding = "UTF-8"
	options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.named<ProcessResources>("processResources") {
	val props = mapOf("version" to project.version.toString())
	inputs.properties(props)
	filesMatching("plugin.yml") {
		expand(props)
	}
}
