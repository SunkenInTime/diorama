// Diorama Bridge: a Spigot, Paper and Folia plugin that drives Diorama clients over the
// diorama:share plugin channel (docs/server-api.md), and the Java API other plugins compile
// against. One jar for every server from Minecraft 1.20.1 on: it compiles against Spigot's 1.20.1
// API alone, so naming anything Paper or Folia added fails this build.
plugins {
	`java-library`
}

group = "dev.diorama"
version = property("mod_version") as String
base.archivesName = "diorama-bridge"

repositories {
	maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/") { name = "Spigot" }
	mavenCentral()
}

dependencies {
	compileOnly("org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")
	// Spigot's API is annotated with these; without them javac warns about every annotated class.
	compileOnly("org.jetbrains:annotations:24.1.0")
	testImplementation("org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT")
	testCompileOnly("org.jetbrains:annotations:24.1.0")
	testImplementation(platform("org.junit:junit-bom:5.11.4"))
	testImplementation("org.junit.jupiter:junit-jupiter")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
	withSourcesJar()
	withJavadocJar()
}

// Java 17, which Minecraft 1.20.1 servers run on.
tasks.withType<JavaCompile>().configureEach {
	options.release.set(17)
	options.encoding = "UTF-8"
	options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.named<Javadoc>("javadoc") {
	(options as StandardJavadocDocletOptions).apply {
		encoding = "UTF-8"
		addStringOption("-release", "17")
		addBooleanOption("Xdoclint:all", true)
		addBooleanOption("Xwerror", true)
	}
}

tasks.named<ProcessResources>("processResources") {
	val props = mapOf("version" to project.version.toString())
	inputs.properties(props)
	filesMatching("plugin.yml") {
		expand(props)
	}
}

tasks.named<Jar>("jar") {
	manifest.attributes(
		"Implementation-Title" to "Diorama Bridge",
		"Implementation-Version" to project.version.toString(),
	)
	from(rootProject.file("LICENSE")) {
		rename { "${it}_diorama-bridge" }
	}
}

tasks.named<Test>("test") {
	useJUnitPlatform()
}
