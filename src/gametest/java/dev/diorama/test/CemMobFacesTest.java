package dev.diorama.test;

import com.mojang.blaze3d.platform.NativeImage;
import dev.diorama.Diorama;
import dev.diorama.MapScreen;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.bake.TileKey;
import dev.diorama.render.MobFaces;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;

final class CemMobFacesTest {
	private static final String[] MOBS = {
		"pig", "cow", "chicken", "sheep", "zombie", "skeleton",
		"villager", "creeper", "wolf", "fox", "cat", "iron_golem",
		"horse", "camel", "llama", "goat", "frog", "bat",
		"turtle", "squid", "guardian", "sniffer", "snow_golem", "parrot"
	};
	private static final int FACE_BG_RGB = 0x20D040;
	private static final int FACE_EYE_RGB = 0x20D0FF;
	private static final int OUTSIDE_UV_RGB = 0xD02020;
	private static final int CEM_SLEEP_RGB = 0xD020D0;

	private CemMobFacesTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("time set midnight");
		context.waitFor(mc -> mc.player.onGround(), 600);
		BlockPos at = context.computeOnClient(mc -> mc.player.blockPosition());
		int x = at.getX();
		int y = at.getY();
		int z = at.getZ();
		world.getServer().runCommand("fill " + (x - 14) + " " + y + " " + (z - 16) + " " + (x + 14) + " " + (y + 5) + " " + (z + 12) + " air");
		world.getServer().runCommand("fill " + (x - 14) + " " + (y - 1) + " " + (z - 16) + " " + (x + 14) + " " + (y - 1) + " " + (z + 12) + " grass_block");
		// Place the player south of the grid so the player arrow doesn't cover any mob.
		world.getServer().runCommand("tp @a " + x + " " + y + " " + (z + 10));
		String still = "{NoAI:1b,PersistenceRequired:1b,Silent:1b,Invulnerable:1b,IsImmuneToZombification:1b}";
		int cols = 6;
		int creeperX = x;
		int creeperZ = z;
		for (int i = 0; i < MOBS.length; i++) {
			int mx = x - 8 + (i % cols) * 3;
			int mz = z - 6 + (i / cols) * 3;
			if (MOBS[i].equals("creeper")) {
				creeperX = mx;
				creeperZ = mz;
			}
			world.getServer().runCommand("summon " + MOBS[i] + " " + mx + " " + y + " " + mz + " " + still);
		}
		// A hornless goat off to the side to confirm per-mob setupAnim visibility holds under EMF.
		int hornlessX = x + 11;
		int hornlessZ = z;
		world.getServer().runCommand("summon goat " + hornlessX + " " + y + " " + hornlessZ
			+ " {NoAI:1b,PersistenceRequired:1b,Silent:1b,Invulnerable:1b,HasLeftHorn:0b,HasRightHorn:0b}");
		context.waitTicks(30);
		DioramaClientTest.settle(context, 40);
		context.runOnClient(mc -> Settings.get().radarStyle = Settings.RadarStyle.HEADS);
		Map<String, String> vanillaFaces = describeAll(context, x, z);
		String vanillaHornless = describeAt(context, "goat", hornlessX, hornlessZ);
		logMobs(context, "vanilla");
		context.setScreen(MapScreen::new);
		context.getInput().setCursorPos(0, 0);
		lookAtGrid(context, x, y, z - 1.5, 13.0);
		DioramaClientTest.settle(context, 30);
		context.takeScreenshot("cem-01-vanilla-map-heads");
		context.setScreen(() -> null);

		// Synthetic pack stack checks: normal pack, CEM pack, animation-only JEM, compat pack, and rendered UVs.
		verifySyntheticPackStack(context, creeperX, y, creeperZ);

		// Optional full ground-truth check with the real Fresh Animations zip (and EMF/ETF via --mods).
		String faUrl = System.getenv("DIORAMA_FA_PACK_URL");
		if (faUrl != null && !faUrl.isBlank()) {
			String packName = "FreshAnimations_test.zip";
			String packId = "file/" + packName;
			Path packPath = context.computeOnClient(mc -> mc.getResourcePackDirectory().resolve(packName));
			Throwable failure = null;
			try {
				try {
					java.net.URLConnection conn = URI.create(faUrl).toURL().openConnection();
					conn.setConnectTimeout(15_000);
					conn.setReadTimeout(30_000);
					Files.createDirectories(packPath.getParent());
					try (InputStream in = conn.getInputStream()) {
						Files.copy(in, packPath, StandardCopyOption.REPLACE_EXISTING);
					}
				} catch (IOException e) {
					throw new AssertionError("Failed downloading FreshAnimations pack: " + faUrl, e);
				}
				DioramaClientTest.reloadPacks(context, mc -> {
					mc.getResourcePackRepository().reload();
					if (!mc.getResourcePackRepository().addPack(packId)) {
						throw new AssertionError("FreshAnimations pack did not load: " + packId);
					}
				});
				context.waitTicks(40);
				logMobs(context, "fresh-animations");
				// Confirm EMF actually replaced models so this run really exercised the EMF vanillaRoot path.
				assertEmfModel(context, "horse");
				assertEmfModel(context, "parrot");
				assertSource(context, "pig", "vanilla", "FreshAnimations alone");
				assertSource(context, "cow", "vanilla", "FreshAnimations alone");
				assertSource(context, "chicken", "vanilla", "FreshAnimations alone");
				assertSource(context, "villager", "vanilla", "FreshAnimations alone");
				assertSource(context, "horse", "vanilla", "FreshAnimations alone");
				assertSource(context, "parrot", "vanilla", "FreshAnimations alone");
				Map<String, String> faFaces = describeAll(context, x, z);
				for (String mob : MOBS) {
					String expected = vanillaFaces.get(mob);
					String actual = faFaces.get(mob);
					if (expected == null || !expected.equals(actual)) {
						throw new AssertionError("Face layout changed under FreshAnimations for " + mob + ": expected " + expected + ", got " + actual);
					}
				}
				//? if >=1.21.2 {
				String faHornless = describeAt(context, "goat", hornlessX, hornlessZ);
				if (vanillaHornless == null || !vanillaHornless.equals(faHornless) || faHornless.equals(faFaces.get("goat"))) {
					throw new AssertionError("Hornless goat visibility lost under EMF+FreshAnimations: vanilla=" + vanillaHornless
						+ ", fa=" + faHornless + ", horned=" + faFaces.get("goat"));
				}
				//?}
				context.setScreen(MapScreen::new);
				context.getInput().setCursorPos(0, 0);
				lookAtGrid(context, x, y, z - 1.5, 13.0);
				DioramaClientTest.settle(context, 30);
				context.takeScreenshot("cem-02-fa-map-heads");
				context.runOnClient(mc -> Settings.get().radarStyle = Settings.RadarStyle.FRAMED);
				DioramaClientTest.settle(context, 20);
				context.takeScreenshot("cem-03-fa-map-framed");
				context.runOnClient(mc -> Settings.get().radarStyle = Settings.RadarStyle.HEADS);
				context.setScreen(() -> null);
				DioramaClientTest.settle(context, 20);
				context.takeScreenshot("cem-04-fa-minimap");
			} catch (Throwable t) {
				failure = t;
				throw t;
			} finally {
				try {
					context.setScreen(() -> null);
					context.runOnClient(mc -> Settings.get().radarStyle = Settings.RadarStyle.HEADS);
					DioramaClientTest.reloadPacks(context, mc -> mc.getResourcePackRepository().removePack(packId));
				} catch (Throwable cleanup) {
					if (failure != null) {
						failure.addSuppressed(cleanup);
					} else {
						throw cleanup;
					}
				} finally {
					try {
						Files.deleteIfExists(packPath);
					} catch (IOException ignored) {
					}
				}
			}
		}

		world.getServer().runCommand("time set noon");
		world.getServer().runCommand("kill @e[type=!player]");
		context.waitTicks(10);
	}

	private static void verifySyntheticPackStack(ClientGameTestContext context, int creeperX, int y, int creeperZ) {
		Path dir = context.computeOnClient(mc -> mc.getResourcePackDirectory());
		String baseName = "diorama-test-cem-base";
		String cemName = "diorama-test-cem-pack";
		String compatName = "diorama-test-cem-compat";
		String baseId = "file/" + baseName;
		String cemId = "file/" + cemName;
		String compatId = "file/" + compatName;
		Path basePack = dir.resolve(baseName);
		Path cemPack = dir.resolve(cemName);
		Path compatPack = dir.resolve(compatName);
		try {
			// Base texture pack: patterned creeper face (green face + cyan eyes at vanilla UV, red elsewhere) & zombie.
			writePackMcmeta(basePack, "Diorama test: base texture pack");
			writePatternedCreeperTexture(basePack.resolve("assets/minecraft/textures/entity/creeper/creeper.png"));
			writeSolidTexture(basePack.resolve("assets/minecraft/textures/entity/zombie/zombie.png"), 64, 64, 0xFF3377AA);

			// CEM pack: geometry-replacing creeper.jem + sleeping magenta creeper texture,
			// plus an animation-only zombie.jem (no boxes/submodels) that must NOT discard zombie.png.
			writePackMcmeta(cemPack, "Diorama test: CEM pack");
			Path creeperJem = cemPack.resolve("assets/minecraft/optifine/cem/creeper.jem");
			Files.createDirectories(creeperJem.getParent());
			Files.writeString(creeperJem, "{\"textureSize\":[64,32],\"models\":[{\"part\":\"head\",\"id\":\"head\",\"boxes\":[{\"coordinates\":[-4,0,-4,8,8,8],\"textureOffset\":[0,0]}]}]}");
			Path zombieJem = cemPack.resolve("assets/minecraft/optifine/cem/zombie.jem");
			Files.writeString(zombieJem, "{\"textureSize\":[64,64],\"models\":[{\"part\":\"body\",\"id\":\"body\",\"animations\":[]}]}");
			writeSolidTexture(cemPack.resolve("assets/minecraft/textures/entity/creeper/creeper.png"), 64, 32, 0xFF000000 | CEM_SLEEP_RGB);
			writeSolidTexture(cemPack.resolve("assets/minecraft/textures/entity/zombie/zombie.png"), 64, 64, 0xFFAA4488);

			// Compat pack stacked above the CEM pack (like Bare Bones x Fresh Animations): no JEMs, overrides creeper texture.
			writePackMcmeta(compatPack, "Diorama test: CEM compat pack");
			writeSolidTexture(compatPack.resolve("assets/minecraft/textures/entity/creeper/creeper.png"), 64, 32, 0xFF000000 | CEM_SLEEP_RGB);

			// 1. Base pack alone: both creeper and zombie use the base pack.
			DioramaClientTest.reloadPacks(context, mc -> {
				mc.getResourcePackRepository().reload();
				if (!mc.getResourcePackRepository().addPack(baseId)) {
					throw new AssertionError("Base pack didn't load");
				}
			});
			assertSource(context, "creeper", baseId, "base texture pack alone");
			assertSource(context, "zombie", baseId, "base texture pack alone");

			// 2. CEM pack added on top of base pack: creeper falls back to base pack; zombie (animation-only JEM) keeps CEM pack.
			DioramaClientTest.reloadPacks(context, mc -> {
				if (!mc.getResourcePackRepository().addPack(cemId)) {
					throw new AssertionError("CEM pack didn't load");
				}
			});
			assertSource(context, "creeper", baseId, "CEM pack over base texture pack");
			assertSource(context, "zombie", cemId, "animation-only zombie.jem must not discard retexture");

			// 3. Compat pack added on top of CEM pack: creeper still renders the base pack's patterned face with accurate UVs.
			DioramaClientTest.reloadPacks(context, mc -> {
				if (!mc.getResourcePackRepository().addPack(compatId)) {
					throw new AssertionError("Compat pack didn't load");
				}
			});
			assertSource(context, "creeper", baseId, "compat pack over CEM pack over base pack");
			verifyCreeperFallbackPixels(context, creeperX, y, creeperZ);

			// 4. Remove base pack (leaving CEM + compat over vanilla): creeper falls back to vanilla.
			DioramaClientTest.reloadPacks(context, mc -> mc.getResourcePackRepository().removePack(baseId));
			assertSource(context, "creeper", "vanilla", "CEM + compat pack over vanilla");
			assertSource(context, "zombie", cemId, "animation-only zombie.jem after base removed");
		} catch (IOException e) {
			throw new AssertionError(e);
		} finally {
			DioramaClientTest.reloadPacks(context, mc -> {
				mc.getResourcePackRepository().removePack(compatId);
				mc.getResourcePackRepository().removePack(cemId);
				mc.getResourcePackRepository().removePack(baseId);
			});
			deleteTree(compatPack);
			deleteTree(cemPack);
			deleteTree(basePack);
		}
		assertSource(context, "creeper", "vanilla", "packs removed");
		assertSource(context, "zombie", "vanilla", "packs removed");
	}

	/**
	 * Opens the fullscreen map centred on the creeper and inspects the rendered pixels at screen
	 * centre: confirms the fallback MapTexture renders the base pack's green face + cyan eyes at
	 * vanilla UV (8,8 8x8) rather than the red outside-UV pixels or the CEM pack's magenta pixels.
	 */
	private static void verifyCreeperFallbackPixels(ClientGameTestContext context, int creeperX, int y, int creeperZ) {
		context.setScreen(MapScreen::new);
		context.getInput().setCursorPos(0, 0);
		lookAtGrid(context, creeperX + 0.5, y, creeperZ + 0.5, 16.0);
		DioramaClientTest.settle(context, 20);
		Path shot = context.takeScreenshot("cem-synthetic-creeper-uv");
		context.setScreen(() -> null);
		BufferedImage image;
		try {
			image = ImageIO.read(shot.toFile());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		int cx = image.getWidth() / 2;
		int cy = image.getHeight() / 2;
		int r = 40;
		boolean sawFace = false;
		boolean sawOutside = false;
		boolean sawCem = false;
		int minFaceX = Integer.MAX_VALUE;
		int maxFaceX = Integer.MIN_VALUE;
		int minFaceY = Integer.MAX_VALUE;
		int maxFaceY = Integer.MIN_VALUE;
		for (int py = Math.max(0, cy - r); py <= Math.min(image.getHeight() - 1, cy + r); py++) {
			for (int px = Math.max(0, cx - r); px <= Math.min(image.getWidth() - 1, cx + r); px++) {
				int rgb = image.getRGB(px, py);
				if (closeRgb(rgb, FACE_BG_RGB)) {
					sawFace = true;
					minFaceX = Math.min(minFaceX, px);
					maxFaceX = Math.max(maxFaceX, px);
					minFaceY = Math.min(minFaceY, py);
					maxFaceY = Math.max(maxFaceY, py);
				} else if (closeRgb(rgb, OUTSIDE_UV_RGB)) {
					sawOutside = true;
				} else if (closeRgb(rgb, CEM_SLEEP_RGB)) {
					sawCem = true;
				}
			}
		}
		boolean sawLeftEye = false;
		boolean sawRightEye = false;
		if (sawFace) {
			double midX = (minFaceX + maxFaceX) / 2.0;
			for (int py = minFaceY; py <= maxFaceY; py++) {
				for (int px = minFaceX; px <= maxFaceX; px++) {
					if (closeRgb(image.getRGB(px, py), FACE_EYE_RGB)) {
						if (px < midX) {
							sawLeftEye = true;
						} else if (px > midX) {
							sawRightEye = true;
						}
					}
				}
			}
		}
		if (!sawFace || !sawLeftEye || !sawRightEye || sawOutside || sawCem) {
			throw new AssertionError("Fallback creeper UV render mismatch: sawFace=" + sawFace
				+ ", sawLeftEye=" + sawLeftEye + ", sawRightEye=" + sawRightEye
				+ ", sawOutsideUV=" + sawOutside + ", sawCemMagenta=" + sawCem);
		}
	}

	private static boolean closeRgb(int argb, int target) {
		return Math.abs((argb >> 16 & 0xFF) - (target >> 16 & 0xFF)) <= 12
			&& Math.abs((argb >> 8 & 0xFF) - (target >> 8 & 0xFF)) <= 12
			&& Math.abs((argb & 0xFF) - (target & 0xFF)) <= 12;
	}

	private static void writePackMcmeta(Path pack, String description) throws IOException {
		Files.createDirectories(pack);
		//? if >=1.21.9 {
		int format = net.minecraft.SharedConstants.getCurrentVersion().packVersion(net.minecraft.server.packs.PackType.CLIENT_RESOURCES).major();
		String formats = "\"pack_format\": " + format + ", \"min_format\": " + format + ", \"max_format\": " + format;
		//?} else if >=1.21.6 {
		/*int format = net.minecraft.SharedConstants.getCurrentVersion().packVersion(net.minecraft.server.packs.PackType.CLIENT_RESOURCES);
		String formats = "\"pack_format\": " + format;
		*///?} else {
		/*int format = net.minecraft.SharedConstants.getCurrentVersion().getPackVersion(net.minecraft.server.packs.PackType.CLIENT_RESOURCES);
		String formats = "\"pack_format\": " + format;
		*///?}
		Files.writeString(pack.resolve("pack.mcmeta"), "{\"pack\": {" + formats + ", \"description\": \"" + description + "\"}}");
	}

	private static void writePatternedCreeperTexture(Path file) throws IOException {
		Files.createDirectories(file.getParent());
		try (NativeImage img = new NativeImage(64, 32, false)) {
			fill(img, 0, 0, 64, 32, 0xFF000000 | OUTSIDE_UV_RGB);
			fill(img, 8, 8, 8, 8, 0xFF000000 | FACE_BG_RGB);
			fill(img, 9, 10, 2, 2, 0xFF000000 | FACE_EYE_RGB);
			fill(img, 13, 10, 2, 2, 0xFF000000 | FACE_EYE_RGB);
			img.writeToFile(file);
		}
	}

	private static void writeSolidTexture(Path file, int w, int h, int argb) throws IOException {
		Files.createDirectories(file.getParent());
		try (NativeImage img = new NativeImage(w, h, false)) {
			fill(img, 0, 0, w, h, argb);
			img.writeToFile(file);
		}
	}

	private static void fill(NativeImage img, int x, int y, int w, int h, int argb) {
		//? if >=1.21.2 {
		img.fillRect(x, y, w, h, argb);
		//?} else {
		/*int abgr = (argb & 0xFF00FF00) | (argb >> 16 & 0xFF) | (argb & 0xFF) << 16;
		img.fillRect(x, y, w, h, abgr);
		*///?}
	}

	private static void deleteTree(Path root) {
		if (!Files.exists(root)) {
			return;
		}
		try (Stream<Path> walk = Files.walk(root)) {
			walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
		} catch (IOException ignored) {
		}
	}

	private static void lookAtGrid(ClientGameTestContext context, double x, double y, double z, double zoom) {
		context.runOnClient(mc -> {
			if (mc.gui.screen() instanceof MapScreen screen) {
				screen.lookAt(x, Projection.v(y, z), zoom, TileKey.SURFACE);
			}
		});
	}

	private static Map<String, String> describeAll(ClientGameTestContext context, int x, int z) {
		return context.computeOnClient(mc -> {
			Map<String, String> out = new HashMap<>();
			int cols = 6;
			for (int i = 0; i < MOBS.length; i++) {
				int mx = x - 8 + (i % cols) * 3;
				int mz = z - 6 + (i / cols) * 3;
				for (Entity e : mc.level.entitiesForRendering()) {
					Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
					if (id.getPath().equals(MOBS[i]) && e.blockPosition().getX() == mx && e.blockPosition().getZ() == mz) {
						out.put(MOBS[i], MobFaces.describe(e));
						break;
					}
				}
			}
			return out;
		});
	}

	private static String describeAt(ClientGameTestContext context, String mobName, int mx, int mz) {
		return context.computeOnClient(mc -> {
			for (Entity e : mc.level.entitiesForRendering()) {
				Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
				if (id.getPath().equals(mobName) && e.blockPosition().getX() == mx && e.blockPosition().getZ() == mz) {
					return MobFaces.describe(e);
				}
			}
			return null;
		});
	}

	@SuppressWarnings("rawtypes")
	private static void assertEmfModel(ClientGameTestContext context, String mobName) {
		String rootClass = context.computeOnClient(mc -> {
			for (Entity e : mc.level.entitiesForRendering()) {
				Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
				if (!id.getPath().equals(mobName)) {
					continue;
				}
				EntityRenderer r = mc.getEntityRenderDispatcher().getRenderer(e);
				if (r instanceof LivingEntityRenderer living) {
					//? if >=1.21.2 {
					return living.getModel().root().getClass().getName();
					//?} else {
					/*try {
						Object emfRoot = living.getModel().getClass().getMethod("emf$getEMFRootModel").invoke(living.getModel());
						return emfRoot != null ? emfRoot.getClass().getName() : living.getModel().getClass().getName();
					} catch (ReflectiveOperationException | RuntimeException ex) {
						return living.getModel().getClass().getName();
					}
					*///?}
				}
			}
			return "missing";
		});
		if (!rootClass.contains("EMFModelPart")) {
			throw new AssertionError("Expected EMF custom model for " + mobName + ", got " + rootClass);
		}
	}

	private static void assertSource(ClientGameTestContext context, String mobName, String expectedPack, String stage) {
		String got = context.computeOnClient(mc -> {
			for (Entity e : mc.level.entitiesForRendering()) {
				Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
				if (id.getPath().equals(mobName)) {
					return String.valueOf(MobFaces.textureSource(e));
				}
			}
			return "missing";
		});
		if (!expectedPack.equals(got)) {
			throw new AssertionError("CEM texture source for " + mobName + " (" + stage + "): expected " + expectedPack + ", got " + got);
		}
	}

	@SuppressWarnings({"rawtypes"})
	private static void logMobs(ClientGameTestContext context, String stage) {
		context.runOnClient(mc -> {
			for (String name : MOBS) {
				for (Entity e : mc.level.entitiesForRendering()) {
					Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
					if (!id.getPath().equals(name)) {
						continue;
					}
					String rootClass = "none";
					EntityRenderer r = mc.getEntityRenderDispatcher().getRenderer(e);
					if (r instanceof LivingEntityRenderer living) {
						//? if >=1.21.2 {
						rootClass = living.getModel().root().getClass().getName();
						//?} else {
						/*rootClass = living.getModel().getClass().getName();
						*///?}
					}
					Diorama.LOGGER.info("CEM-CHECK [{}] {} | source={} | face={} | modelFace={} | root={}",
						stage, name, MobFaces.textureSource(e), MobFaces.describe(e), MobFaces.describeFromModel(e), rootClass);
					break;
				}
			}
		});
	}
}
