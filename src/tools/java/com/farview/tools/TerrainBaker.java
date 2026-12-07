package com.farview.tools;

import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import net.runelite.cache.MapImageDumper;
import net.runelite.cache.fs.Store;
import net.runelite.cache.region.Region;
import net.runelite.cache.region.RegionLoader;

/**
 * Reads the local OSRS game cache and bakes one file holding the height and ground color of every
 * surface tile in the world. The Far View plugin draws that file as low-detail distant terrain.
 *
 * Only the terrain part of the map is used, which is not encrypted, so no XTEA keys are needed.
 *
 * File format (gzipped, big-endian):
 *   int magic 'FVT1', int regionCount
 *   per region: int regionId, short[64*64] heights, int[64*64] rgb colors (0 = no ground)
 *   arrays are indexed [x * 64 + y] with y pointing north, like the game.
 */
public class TerrainBaker
{
	static final int MAGIC = 0x46565431; // "FVT1"

	// Everything at or above this region y is underground, instanced or otherwise not the overworld
	private static final int MAX_SURFACE_REGION_Y = 80;

	// MapImageDumper draws each tile as a 4x4 block of pixels
	private static final int PIXELS_PER_TILE = 4;

	public static void main(String[] args) throws IOException
	{
		File liveCache = new File(args[0]);
		File outFile = new File(args[1]);

		// Copy the cache first so we never touch the files the game client has open
		File cacheCopy = Files.createTempDirectory("farview-cache").toFile();
		for (File f : liveCache.listFiles())
		{
			if (f.getName().startsWith("main_file_cache"))
			{
				Files.copy(f.toPath(), new File(cacheCopy, f.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
			}
		}

		try (Store store = new Store(cacheCopy))
		{
			store.load();

			RegionLoader regionLoader = new RegionLoader(store, regionId -> null);
			regionLoader.loadRegions();
			regionLoader.calculateBounds();

			MapImageDumper dumper = new MapImageDumper(store, regionLoader);
			dumper.setRenderObjects(false);
			dumper.setRenderIcons(false);
			dumper.setRenderWalls(false);
			dumper.setRenderLabels(false);
			dumper.load();

			List<Region> surface = new ArrayList<>();
			for (Region region : regionLoader.getRegions())
			{
				if (region.getRegionY() < MAX_SURFACE_REGION_Y)
				{
					surface.add(region);
				}
			}

			outFile.getParentFile().mkdirs();
			try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new FileOutputStream(outFile)))))
			{
				out.writeInt(MAGIC);
				out.writeInt(surface.size());

				for (Region region : surface)
				{
					out.writeInt(region.getRegionID());

					for (int x = 0; x < Region.X; x++)
					{
						for (int y = 0; y < Region.Y; y++)
						{
							out.writeShort(region.getTileHeight(0, x, y));
						}
					}

					int[] colors = tileColors(dumper.drawRegion(region, 0));
					for (int color : colors)
					{
						out.writeInt(color);
					}
				}
			}

			System.out.println("Baked " + surface.size() + " surface regions to " + outFile);
		}
		finally
		{
			for (File f : cacheCopy.listFiles())
			{
				f.delete();
			}
			cacheCopy.delete();
		}
	}

	/**
	 * Averages each tile's 4x4 pixel block down to one color. The image has north at the top,
	 * so the rows are flipped back to the game's y-up order. Black pixels are empty ground.
	 */
	private static int[] tileColors(BufferedImage image)
	{
		int[] colors = new int[Region.X * Region.Y];
		for (int x = 0; x < Region.X; x++)
		{
			for (int y = 0; y < Region.Y; y++)
			{
				int imageY = Region.Y - 1 - y;
				int r = 0, g = 0, b = 0, count = 0;
				for (int px = 0; px < PIXELS_PER_TILE; px++)
				{
					for (int py = 0; py < PIXELS_PER_TILE; py++)
					{
						int rgb = image.getRGB(x * PIXELS_PER_TILE + px, imageY * PIXELS_PER_TILE + py) & 0xFFFFFF;
						if (rgb != 0)
						{
							r += rgb >> 16 & 0xFF;
							g += rgb >> 8 & 0xFF;
							b += rgb & 0xFF;
							count++;
						}
					}
				}

				if (count > 0)
				{
					// Keep 0 meaning "no ground" by never writing pure black for real ground
					int rgb = (r / count) << 16 | (g / count) << 8 | (b / count);
					colors[x * Region.Y + y] = rgb == 0 ? 0x010101 : rgb;
				}
			}
		}
		return colors;
	}
}
