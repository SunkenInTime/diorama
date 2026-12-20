//? if >=1.21.6 {
package dev.diorama.render.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
//? if >=26.2 {
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
//?} else if >=1.21.11 {
/*import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
*///?} else {
/*import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
*///?}
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import net.minecraft.client.gui.render.TextureSetup;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

// A MapTexture as a GpuTexture and a view of it, drawn through GUI render state (1.21.6 on).
final class StateTexture implements MapTexture {
	/** Largest reusable staging buffer kept between uploads (1 MiB covers 512x512 tiles and 256x256 masks). */
	private static final int MAX_RETAINED_STAGING = 1 << 20;
	/** Reusable off-heap staging buffer for texture uploads. Render thread only. */
	private static @Nullable ByteBuffer stagingBytes;
	private static @Nullable IntBuffer stagingInts;

	private final GpuTexture texture;
	private final GpuTextureView view;

	StateTexture(String label, int size, int levels) {
		this(label, size, levels, false);
	}

	/** {@code target}: also drawn into, as a render pass's colour (FogLayer). */
	StateTexture(String label, int size, int levels, boolean target) {
		GpuDevice device = RenderSystem.getDevice();
		int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | (target ? GpuTexture.USAGE_RENDER_ATTACHMENT : 0);
		//? if >=26.2 {
		this.texture = device.createTexture(label, usage, GpuFormat.RGBA8_UNORM, size, size, 1, levels);
		//?} else {
		/*this.texture = device.createTexture(label, usage, TextureFormat.RGBA8, size, size, 1, levels);
		*///?}
		this.view = device.createTextureView(this.texture);
	}

	@Override
	public void write(int level, int x, int y, int edge, int[] abgr) {
		int pixels = edge * edge;
		int bytes = pixels * 4;
		ByteBuffer buffer;
		IntBuffer ints;
		boolean temporary = bytes > MAX_RETAINED_STAGING;
		if (temporary) {
			buffer = MemoryUtil.memAlloc(bytes).order(ByteOrder.LITTLE_ENDIAN);
			ints = buffer.asIntBuffer();
		} else {
			if (stagingBytes == null || stagingBytes.capacity() < bytes) {
				if (stagingBytes != null) {
					MemoryUtil.memFree(stagingBytes);
				}
				stagingBytes = MemoryUtil.memAlloc(bytes).order(ByteOrder.LITTLE_ENDIAN);
				stagingInts = stagingBytes.asIntBuffer();
			}
			buffer = stagingBytes;
			ints = stagingInts;
		}
		try {
			ints.clear().limit(pixels);
			ints.put(abgr, 0, pixels);
			buffer.clear().limit(bytes);
			//? if >=26.2 {
			RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, buffer, level, 0, x, y, edge, edge);
			//?} else if >=1.21.9 {
			/*RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, buffer, NativeImage.Format.RGBA, level, 0, x, y, edge, edge);
			*///?} else {
			/*ints.clear().limit(pixels);
			RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, ints, NativeImage.Format.RGBA, level, 0, x, y, edge, edge);
			*///?}
		} finally {
			if (temporary) {
				MemoryUtil.memFree(buffer);
			}
		}
	}

	// The texture as the only one of a draw, sampled the given way.
	TextureSetup single(Sampling sampling) {
		//? if >=1.21.11 {
		return TextureSetup.singleTexture(this.view, sampler(sampling));
		//?} else {
		/*this.sampleWith(sampling);
		return TextureSetup.singleTexture(this.view);
		*///?}
	}

	// Two textures for one draw, each sampled its own way.
	static TextureSetup pair(StateTexture first, Sampling firstSampling, StateTexture second, Sampling secondSampling) {
		//? if >=1.21.11 {
		return TextureSetup.doubleTexture(first.view, sampler(firstSampling), second.view, sampler(secondSampling));
		//?} else {
		/*first.sampleWith(firstSampling);
		second.sampleWith(secondSampling);
		return TextureSetup.doubleTexture(first.view, second.view);
		*///?}
	}

	// Three textures for one draw, each sampled its own way.
	static TextureSetup triple(StateTexture first, Sampling firstSampling, StateTexture second, Sampling secondSampling, StateTexture third, Sampling thirdSampling) {
		//? if >=1.21.11 {
		return new TextureSetup(first.view, second.view, third.view, sampler(firstSampling), sampler(secondSampling), sampler(thirdSampling));
		//?} else {
		/*first.sampleWith(firstSampling);
		second.sampleWith(secondSampling);
		third.sampleWith(thirdSampling);
		return new TextureSetup(first.view, second.view, third.view);
		*///?}
	}

	GpuTextureView view() {
		return this.view;
	}

	//? if >=1.21.11 {
	static GpuSampler samplerFor(Sampling sampling) {
		return sampler(sampling);
	}

	private static GpuSampler sampler(Sampling sampling) {
		return switch (sampling) {
			case TILE_SMOOTH, TILE_AREA, TILE_CRISP -> RenderSystem.getSamplerCache().getSampler(
				AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, sampling.crisp() ? FilterMode.NEAREST : FilterMode.LINEAR, true
			);
			case CLAMP_LINEAR -> RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
			case CLAMP_CRISP -> RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
			case REPEAT_LINEAR -> RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
		};
	}
	//?} else {
	/*// Before 1.21.11 a texture carried its own sampling state instead of each draw choosing a
	// sampler. Render state draws at the end of the frame, so the last setting in a frame wins;
	// each texture is only ever drawn one way per frame.
	void sampleWith(Sampling sampling) {
		this.texture.setAddressMode(sampling.repeats() ? AddressMode.REPEAT : AddressMode.CLAMP_TO_EDGE);
		this.texture.setTextureFilter(FilterMode.LINEAR, sampling.crisp() ? FilterMode.NEAREST : FilterMode.LINEAR, sampling.mipmapped());
	}
	*///?}

	@Override
	public void close() {
		this.view.close();
		this.texture.close();
	}
}
//?}
