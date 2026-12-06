// Shared by every build script: Java level, resource expansion and the jar's contents.
val javaVersion = (project.property("java_version") as String).toInt()
val resourceProps = mapOf(
	"version" to project.version.toString(),
	"minecraft" to project.property("minecraft_dep") as String,
	"loader" to project.property("loader_version") as String,
	"java" to javaVersion.toString(),
) + listOfNotNull(
	project.findProperty("neoforge_dep")?.let { "neoforge" to it as String },
	project.findProperty("forge_dep")?.let { "forge" to it as String },
)

tasks.named<ProcessResources>("processResources") {
	val props = resourceProps
	inputs.properties(props)
	filesMatching(listOf("fabric.mod.json", "META-INF/neoforge.mods.toml", "META-INF/mods.toml", "diorama.mixins.json")) {
		expand(props)
	}
	// The vanilla colour table made for this jar's Minecraft version (the vanilla-table game test),
	// under the one name the code reads.
	val table = "${project.property("minecraft_version")}.dat"
	exclude { it.path.startsWith("diorama/vanilla/") && it.name != table }
	filesMatching("diorama/vanilla/$table") {
		path = "diorama/vanilla_looks.dat"
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.release.set(javaVersion)
	options.encoding = "UTF-8"
	// Removal warnings are on by default; old versions' own APIs (1.20.1's ResourceLocation) raise them.
	options.compilerArgs.addAll(listOf("-Xmaxerrs", "5000", "-Xlint:empty,fallthrough,finally,divzero,overrides,-removal"))
	// Not the game-test window shim: it injects into methods some versions lack (require = 0), which
	// Forge's Mixin processor warns about.
	if (!name.contains("Gameshim")) {
		options.compilerArgs.add("-Werror")
	}
	// -Xlint:dangling-doc-comments was added in JDK 23; NeoForge toolchains on older versions run javac 21.
	val compiler = javaCompiler
	options.compilerArgumentProviders.add(CommandLineArgumentProvider {
		val javacMajor = compiler.orNull?.metadata?.languageVersion?.asInt() ?: JavaVersion.current().majorVersion.toInt()
		if (javacMajor >= 23) listOf("-Xlint:dangling-doc-comments") else emptyList()
	})
}

configure<JavaPluginExtension> {
	withSourcesJar()
	sourceCompatibility = JavaVersion.toVersion(javaVersion)
	targetCompatibility = JavaVersion.toVersion(javaVersion)
}

// Mod Menu's API is compiled against stand-ins in src/main; the real one comes with Mod Menu.
tasks.withType<Jar>().configureEach {
	exclude("com/terraformersmc/**")
}

tasks.named<Jar>("jar") {
	from(rootProject.file("LICENSE")) {
		rename { "${it}_diorama" }
	}
}

// The addon API (api/), compiled once for every version. Its classes and resources join this
// version's main output as they are: the jar carries them (copied in, not as a jar inside the jar),
// development runs load them as part of Diorama, and the main source and the tests compile
// against them.
evaluationDependsOn(":api")
val apiMain = project(":api").extensions.getByType(SourceSetContainer::class.java).getByName("main")
extensions.getByType(SourceSetContainer::class.java).named("main") {
	for (dir in apiMain.output.classesDirs.files) {
		output.dir(mapOf("builtBy" to ":api:compileJava"), dir)
	}
	output.dir(mapOf("builtBy" to ":api:processResources"), apiMain.output.resourcesDir!!)
}
dependencies {
	"compileOnly"(apiMain.output)
}
// The game tests drive the test addons (testaddon/), which a run installs as jars of their own.
evaluationDependsOn(":testaddon")
val testAddons = project(":testaddon").extensions.getByType(SourceSetContainer::class.java)
extensions.getByType(SourceSetContainer::class.java).matching { it.name == "gametest" }.configureEach {
	for (name in listOf("main", "broken", "linkage", "assertion", "unprintable", "overflow", "recursive")) {
		dependencies.add(compileOnlyConfigurationName, testAddons.getByName(name).output)
	}
}

object JavaText {
	// Java with its comments blanked out, string literals and line breaks kept, for the checks below
	// to read code alone. A block comment right after a Stonecutter //? line is another version's
	// code, so it stays.
	fun code(text: String): String {
		val out = StringBuilder(text.length)
		var i = 0
		var afterDirective = false
		while (i < text.length) {
			when {
				text.startsWith("//", i) -> {
					val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
					afterDirective = text.startsWith("//?", i)
					i = end
				}
				text.startsWith("/*", i) -> {
					val end = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
					if (afterDirective) {
						out.append(code(text.substring(i + 2, maxOf(i + 2, end - 2))))
						i = end
					} else {
						while (i < end) out.append(if (text[i++] == '\n') '\n' else ' ')
					}
					afterDirective = false
				}
				text[i].isWhitespace() -> out.append(text[i++])
				text.startsWith("\"\"\"", i) -> {
					val end = text.indexOf("\"\"\"", i + 3).let { if (it < 0) text.length else it + 3 }
					out.append(text, i, end)
					i = end
					afterDirective = false
				}
				text[i] == '"' || text[i] == '\'' -> {
					val quote = text[i]
					var j = i + 1
					while (j < text.length && text[j] != quote && text[j] != '\n') j += if (text[j] == '\\') 2 else 1
					val end = minOf(j + 1, text.length)
					out.append(text, i, end)
					i = end
					afterDirective = false
				}
				else -> {
					out.append(text[i++])
					afterDirective = false
				}
			}
		}
		return out.toString()
	}
}

afterEvaluate {
	val releaseTask = listOf("remapJar", "reobfJar").firstOrNull { it in tasks.names } ?: "jar"
	val releaseJar = tasks.named(releaseTask).map { task -> task.outputs.files.files.single { it.name.endsWith(".jar") } }
	val apiJar = project(":api").tasks.named<Jar>("jar").flatMap { it.archiveFile }

	// Remapping the jar to the names a real install uses (Fabric up to 1.21.11, Forge) rewrites
	// every class through ASM, the API's too: nothing in them is renamed, but their constant pools
	// come out reordered. Put javac's bytes back, so every version's jar carries the same files.
	if (releaseTask != "jar") {
		tasks.named(releaseTask) {
			inputs.file(apiJar)
			doLast {
				val out = outputs.files.files.single { it.name.endsWith(".jar") }
				java.util.zip.ZipFile(apiJar.get().asFile).use { api ->
					java.nio.file.FileSystems.newFileSystem(out.toPath(), mapOf<String, Any>()).use { jar ->
						for (entry in api.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("dev/diorama/api/") }) {
							val target = jar.getPath(entry.name)
							if (!java.nio.file.Files.exists(target)) {
								// checkApiCopy says so.
								continue
							}
							// The time remapping gave it, so the jar stays the same from build to build.
							val time = java.nio.file.Files.getLastModifiedTime(target)
							java.nio.file.Files.write(target, api.getInputStream(entry).readBytes())
							java.nio.file.Files.setLastModifiedTime(target, time)
						}
					}
				}
			}
		}
	}

	// Checks the release jar carries the API exactly as api/ built it: the same files, byte for
	// byte, and none of them naming a Minecraft, mod loader or Diorama class outside the API. Part
	// of ./gradlew build, through check.
	val checkApiCopy = tasks.register("checkApiCopy") {
		group = "verification"
		description = "Checks the release jar carries the addon API classes exactly as api/ compiled them, with no Minecraft references."
		dependsOn(releaseTask)
		inputs.file(apiJar)
		inputs.files(releaseJar)
		val marker = layout.buildDirectory.file("checkApiCopy/ok")
		outputs.file(marker)
		doLast {
			fun apiEntries(jar: File): Map<String, ByteArray> = java.util.zip.ZipFile(jar).use { zip ->
				zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("dev/diorama/api/") }
					.associate { it.name to zip.getInputStream(it).readBytes() }
			}
			// Every name a class file's constant pool spells out: classes, descriptors, signatures.
			fun names(bytes: ByteArray): List<String> {
				val data = java.io.DataInputStream(bytes.inputStream())
				data.readInt()
				data.readUnsignedShort()
				data.readUnsignedShort()
				val count = data.readUnsignedShort()
				val out = mutableListOf<String>()
				var i = 1
				while (i < count) {
					when (val tag = data.readUnsignedByte()) {
						1 -> out.add(data.readUTF())
						3, 4, 9, 10, 11, 12, 17, 18 -> data.readInt()
						5, 6 -> {
							data.readLong()
							i++
						}
						7, 8, 16, 19, 20 -> data.readUnsignedShort()
						15 -> {
							data.readUnsignedByte()
							data.readUnsignedShort()
						}
						else -> throw GradleException("Unknown constant pool tag $tag")
					}
					i++
				}
				return out
			}
			val apiFile = apiJar.get().asFile
			val releaseFile = releaseJar.get()
			val expected = apiEntries(apiFile)
			val actual = apiEntries(releaseFile)
			val problems = mutableListOf<String>()
			if (expected.none { it.key.endsWith(".class") }) {
				problems.add("${apiFile.name} has no API classes")
			}
			(expected.keys - actual.keys).sorted().forEach { problems.add("missing $it") }
			(actual.keys - expected.keys).sorted().forEach { problems.add("not in the API jar: $it") }
			expected.keys.filter { it in actual && !expected.getValue(it).contentEquals(actual.getValue(it)) }.sorted()
				.forEach { problems.add("changed from the API jar's: $it") }
			val outside = Regex("net/minecraft|com/mojang|net/fabricmc|net/neoforged|net/minecraftforge|cpw/mods|dev/diorama/(?!api/)")
			for ((name, bytes) in actual.toSortedMap()) {
				if (name.endsWith(".class")) {
					names(bytes).mapNotNull { outside.find(it)?.let { _ -> it } }.distinct().forEach { problems.add("$name names $it") }
				}
			}
			if (problems.isNotEmpty()) {
				throw GradleException("The addon API in ${releaseFile.name} isn't api/'s:\n  " + problems.joinToString("\n  "))
			}
			marker.get().asFile.apply {
				parentFile.mkdirs()
				writeText("${actual.size} API files in ${releaseFile.name} match ${apiFile.name}\n")
			}
			logger.lifecycle("${actual.size} API files in ${releaseFile.name} match ${apiFile.name}, no Minecraft or loader names")
		}
	}
	val checkTranslations = tasks.register("checkTranslations") {
		group = "verification"
		description = "Checks every translation file matches en_us.json (keys, format specifiers, no duplicates) and matches keys used in source."
		val langDir = rootProject.file("src/main/resources/assets/diorama/lang")
		val javaDir = rootProject.file("src/main/java")
		val metaFiles = listOf(
			rootProject.file("src/main/resources/fabric.mod.json"),
			rootProject.file("src/main/resources/META-INF/mods.toml"),
			rootProject.file("src/main/resources/META-INF/neoforge.mods.toml"),
		).filter { it.exists() }
		inputs.dir(langDir)
		inputs.dir(javaDir)
		inputs.files(metaFiles)
		val marker = layout.buildDirectory.file("checkTranslations/ok")
		outputs.file(marker)
		doLast {
			fun parseLangJson(file: File, problems: MutableList<String>): Map<String, String>? {
				val text = file.readText(Charsets.UTF_8)
				var i = 0
				// Only JSON's own whitespace: Kotlin's isWhitespace() would let a no-break space through.
				fun skipWs() {
					while (i < text.length && text[i] in " \t\r\n") i++
				}
				fun readString(): String {
					if (i >= text.length || text[i] != '"') error("expected '\"' at offset $i")
					i++
					val sb = StringBuilder()
					while (i < text.length) {
						val c = text[i++]
						when (c) {
							'"' -> return sb.toString()
							'\\' -> {
								if (i >= text.length) error("unterminated escape at offset $i")
								when (val esc = text[i++]) {
									'"', '\\', '/' -> sb.append(esc)
									'b' -> sb.append('\b')
									'f' -> sb.append('\u000C')
									'n' -> sb.append('\n')
									'r' -> sb.append('\r')
									't' -> sb.append('\t')
									'u' -> {
										val hex = text.substring(i, minOf(i + 4, text.length))
										if (hex.length != 4 || hex.any { it !in "0123456789abcdefABCDEF" }) error("invalid unicode escape '\\u$hex' at offset ${i - 2}")
										sb.append(hex.toInt(16).toChar())
										i += 4
									}
									else -> error("invalid escape '\\$esc' at offset ${i - 1}")
								}
							}
							else -> {
								if (c.code < 0x20) error("unescaped control character at offset ${i - 1}")
								sb.append(c)
							}
						}
					}
					error("unterminated string")
				}
				return try {
					skipWs()
					if (i >= text.length || text[i] != '{') error("expected '{'")
					i++
					skipWs()
					val map = linkedMapOf<String, String>()
					if (i < text.length && text[i] == '}') {
						i++
					} else {
						while (true) {
							skipWs()
							val key = readString()
							skipWs()
							if (i >= text.length || text[i] != ':') error("expected ':' after key \"$key\"")
							i++
							skipWs()
							val value = readString()
							if (map.put(key, value) != null) {
								problems.add("${file.name}: duplicate key \"$key\" — keep one entry")
							}
							skipWs()
							if (i >= text.length) error("unexpected end of file")
							when (text[i]) {
								',' -> i++
								'}' -> {
									i++
									break
								}
								else -> error("expected ',' or '}' at offset $i")
							}
						}
					}
					skipWs()
					if (i != text.length) error("trailing characters at offset $i")
					map
				} catch (e: Exception) {
					problems.add("${file.name}: invalid translation JSON (${e.message})")
					null
				}
			}

			val fmtRegex = Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?([a-zA-Z%])""")
			// Every conversion each argument is used with, so "%1$x %1$s" can't pass for "%1$s".
			fun formatSpecifiers(value: String): Map<Int, Set<Char>> {
				val out = sortedMapOf<Int, MutableSet<Char>>()
				var nextPos = 1
				for (m in fmtRegex.findAll(value)) {
					val conv = m.groupValues[2][0]
					if (conv == '%' || conv == 'n') continue
					val explicit = m.groupValues[1]
					val idx = if (explicit.isNotEmpty()) explicit.toInt() else nextPos++
					out.getOrPut(idx) { sortedSetOf() }.add(conv)
				}
				return out
			}
			// What java.util.Formatter takes for one argument; Minecraft's own translations take only s.
			fun formatProblem(value: String): String? {
				// A % the pattern doesn't take (%<q, a lone %) breaks formatting as surely as a bad conversion.
				val unread = fmtRegex.replace(value, "").count { it == '%' }
				if (unread > 0) return "$unread % sign(s) that aren't a format specifier (write %% for a percent sign)"
				val specifiers = formatSpecifiers(value)
				val invalid = specifiers.values.flatten().filter { it !in "bBhHsScCdoxXeEfgGaA" }
				if (invalid.isNotEmpty()) return "invalid format conversion(s) ${invalid.joinToString { "%$it" }}"
				val mixed = specifiers.filterValues { it.size > 1 }
				if (mixed.isNotEmpty()) return "an argument formatted more than one way $mixed"
				return null
			}

			val problems = mutableListOf<String>()
			val langFiles = langDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name } ?: emptyList()
			val parsed = linkedMapOf<String, Map<String, String>>()
			for (f in langFiles) {
				parseLangJson(f, problems)?.let { parsed[f.name] = it }
			}
			val en = parsed["en_us.json"]
			if (en == null) {
				problems.add("missing en_us.json in ${langDir.path}")
			} else {
				for ((name, entries) in parsed) {
					for ((key, value) in entries) {
						formatProblem(value)?.let { problems.add("$name: \"$key\" has $it") }
						if (value.isBlank()) {
							problems.add("$name: blank value for \"$key\"")
						}
					}
					if (name == "en_us.json") continue
					val missing = (en.keys - entries.keys).sorted()
					val extra = (entries.keys - en.keys).sorted()
					if (missing.isNotEmpty()) {
						problems.add("$name: missing ${missing.size} key(s) present in en_us.json: ${missing.joinToString(", ")} — add translations in $name")
					}
					if (extra.isNotEmpty()) {
						problems.add("$name: ${extra.size} extra key(s) not in en_us.json: ${extra.joinToString(", ")} — remove them or add them to en_us.json")
					}
					for (key in (en.keys intersect entries.keys).sorted()) {
						val enVal = en.getValue(key)
						val trVal = entries.getValue(key)
						val enFmt = formatSpecifiers(enVal)
						val trFmt = formatSpecifiers(trVal)
						if (enFmt != trFmt) {
							problems.add("$name: format specifiers for \"$key\" are $trFmt but en_us.json has $enFmt")
						}
					}
				}

				val allSources = buildString {
					javaDir.walkTopDown().filter { it.isFile && it.name.endsWith(".java") }.forEach { f ->
						append(JavaText.code(f.readText(Charsets.UTF_8)))
						append('\n')
					}
					metaFiles.forEach { f ->
						append(f.readText(Charsets.UTF_8))
						append('\n')
					}
				}
				// Every whole key literal in a call's first argument, so both keys of
				// translatable(many ? "a" : "b") count; a key built from a prefix ends in '.' and is skipped.
				val translatableCall = Regex("""(?:Component\.translatable|KeyMapping)\s*\(""")
				val keyLiteral = Regex(""""((?:diorama|key\.diorama|key\.category\.diorama)\.[a-zA-Z0-9_.-]+)"""")
				fun firstArgument(from: Int): String {
					var depth = 0
					var i = from
					while (i < allSources.length) {
						when (allSources[i]) {
							'(', '[', '{' -> depth++
							')', ']', '}' -> if (depth-- == 0) break
							',' -> if (depth == 0) break
							'"' -> {
								i++
								while (i < allSources.length && allSources[i] != '"') i += if (allSources[i] == '\\') 2 else 1
							}
						}
						i++
					}
					return allSources.substring(from, minOf(i, allSources.length))
				}
				val missingInEn = translatableCall.findAll(allSources)
					.flatMap { call -> keyLiteral.findAll(firstArgument(call.range.last + 1)).map { it.groupValues[1] } }
					.filter { !it.endsWith(".") && it !in en }
					.distinct()
					.sorted()
					.toList()
				if (missingInEn.isNotEmpty()) {
					problems.add("en_us.json: missing key(s) referenced in source: ${missingInEn.joinToString(", ")} — add them to en_us.json and all other lang files")
				}

				val dynamicPrefixes = Regex(""""((?:diorama|key\.diorama|key\.category\.diorama)\.[a-zA-Z0-9_.-]+(?:\.|%))"""")
					.findAll(allSources)
					.map { it.groupValues[1].trimEnd('%') }
					.toSet()
				val orphaned = en.keys.filter { key ->
					"\"$key\"" !in allSources && dynamicPrefixes.none { key.startsWith(it) }
				}.sorted()
				if (orphaned.isNotEmpty()) {
					problems.add("en_us.json: unused key(s) not referenced in source: ${orphaned.joinToString(", ")} — remove them from all lang files")
				}
			}

			if (problems.isNotEmpty()) {
				throw GradleException("Translation check failed:\n  " + problems.joinToString("\n  "))
			}
			marker.get().asFile.apply {
				parentFile.mkdirs()
				writeText("${parsed.size} translation files verified (${en!!.size} keys each)\n")
			}
			logger.lifecycle("${parsed.size} translation files verified (${en!!.size} keys each)")
		}
	}
	val checkAtomicMoves = tasks.register("checkAtomicMoves") {
		group = "verification"
		description = "Checks file moves go through AtomicFiles, so no write skips its fallback or leaves its temporary file behind."
		val mainJava = rootProject.file("src/main/java")
		inputs.dir(mainJava)
		val marker = layout.buildDirectory.file("checkAtomicMoves/ok")
		outputs.file(marker)
		doLast {
			val owner = mainJava.resolve("dev/diorama/data/AtomicFiles.java")
			// Whole files, so a call split over lines is caught, and a static import of Files.move too.
			val rawMove = Regex("""\bFiles\s*\.\s*move\s*\(|\bATOMIC_MOVE\b|\bimport\s+static\s+java\s*\.\s*nio\s*\.\s*file\s*\.\s*Files\s*\.\s*(?:move|\*)\s*;""")
			val problems = mutableListOf<String>()
			val files = mainJava.walkTopDown().filter { it.isFile && it.name.endsWith(".java") && it != owner }.sortedBy { it.path }.toList()
			for (file in files) {
				val code = JavaText.code(file.readText(Charsets.UTF_8))
				val lines = file.readLines(Charsets.UTF_8)
				for (match in rawMove.findAll(code)) {
					val line = code.substring(0, match.range.first).count { it == '\n' }
					problems.add("${file.relativeTo(mainJava).invariantSeparatorsPath}:${line + 1}: ${lines.getOrElse(line) { "" }.trim()}")
				}
			}
			if (problems.isNotEmpty()) {
				throw GradleException("Files.move outside AtomicFiles; use AtomicFiles.write, writeString, writeBytes, moveReplacing or moveNew:\n  " + problems.joinToString("\n  "))
			}
			marker.get().asFile.apply {
				parentFile.mkdirs()
				writeText("${files.size} Java files move files only through AtomicFiles\n")
			}
		}
	}
	val checkServerProperties = tasks.register("checkServerProperties") {
		group = "verification"
		description = "Checks config/diorama-server.properties is only read and updated through ServerProperties."
		val javaDir = rootProject.file("src/main/java")
		inputs.dir(javaDir)
		val marker = layout.buildDirectory.file("checkServerProperties/ok")
		outputs.file(marker)
		doLast {
			val owner = javaDir.resolve("dev/diorama/share/ServerProperties.java")
			val directFileLiteral = Regex("\"diorama-server\\.properties\"")
			val directResolve = Regex("\\.resolve\\(\\s*(?:ServerProperties|ShareSettings|WebSettings)\\.FILE\\s*\\)")
			val problems = mutableListOf<String>()
			javaDir.walkTopDown()
				.filter { it.isFile && it.name.endsWith(".java") && it != owner }
				.sortedBy { it.path }
				.forEach { file ->
					val rel = file.relativeTo(javaDir).invariantSeparatorsPath
					val code = JavaText.code(file.readText(Charsets.UTF_8))
					if (directFileLiteral.containsMatchIn(code)) {
						problems.add("$rel hard-codes \"diorama-server.properties\": use ServerProperties.FILE and ServerProperties.load(...)")
					}
					if (directResolve.containsMatchIn(code)) {
						problems.add("$rel resolves diorama-server.properties directly: use ServerProperties.load(...) or ServerProperties.path(...)")
					}
				}
			if (problems.isNotEmpty()) {
				throw GradleException("Direct diorama-server.properties access outside ServerProperties:\n  " + problems.joinToString("\n  "))
			}
			marker.get().asFile.apply {
				parentFile.mkdirs()
				writeText("ok\n")
			}
		}
	}
	tasks.named("check") {
		dependsOn(checkApiCopy, checkTranslations, checkAtomicMoves, checkServerProperties)
	}
}
