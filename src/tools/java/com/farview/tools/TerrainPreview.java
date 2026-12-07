package com.farview.tools;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import javax.imageio.ImageIO;

/**
 * Debug tool: draws a top-down, hill-shaded picture of a world area from terrain.bin,
 * so the baked heights and colors can be checked without starting the game.
 *
 * Args: terrain.bin out.png minX minY maxX maxY
 */
public class TerrainPreview
{
	public static void main(String[] args) throws IOException
	{
		Map<Integer, short[]> heights = new HashMap<>();
		Map<Integer, int[]> colors = new HashMap<>();

		try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new FileInputStream(args[0])))))
		{
			if (in.readInt() != TerrainBaker.MAGIC)
			{
				throw new IOException("Not a terrain file");
			}
			int count = in.readInt();
			for (int i = 0; i < count; i++)
			{
				int id = in.readInt();
				short[] h = new short[64 * 64];
				int[] c = new int[64 * 64];
				for (int j = 0; j < h.length; j++)
				{
					h[j] = in.readShort();
				}
				for (int j = 0; j < c.length; j++)
				{
					c[j] = in.readInt();
				}
				heights.put(id, h);
				colors.put(id, c);
			}
		}

		int minX = Integer.parseInt(args[2]), minY = Integer.parseInt(args[3]);
		int maxX = Integer.parseInt(args[4]), maxY = Integer.parseInt(args[5]);
		BufferedImage img = new BufferedImage(maxX - minX, maxY - minY, BufferedImage.TYPE_INT_RGB);

		for (int x = minX; x < maxX; x++)
		{
			for (int y = minY; y < maxY; y++)
			{
				int id = (x >> 6) << 8 | (y >> 6);
				int[] c = colors.get(id);
				if (c == null)
				{
					continue;
				}
				int idx = (x & 63) * 64 + (y & 63);
				int rgb = c[idx];

				// Shade by slope towards the north-west, heights are negative going up
				short[] h = heights.get(id);
				int east = sampleHeight(heights, x + 1, y, h[idx]);
				int north = sampleHeight(heights, x, y + 1, h[idx]);
				float shade = 1f + ((h[idx] - east) - (h[idx] - north)) / 400f;
				shade = Math.max(0.4f, Math.min(1.6f, shade));

				int r = Math.min(255, (int) ((rgb >> 16 & 0xFF) * shade));
				int g = Math.min(255, (int) ((rgb >> 8 & 0xFF) * shade));
				int b = Math.min(255, (int) ((rgb & 0xFF) * shade));
				img.setRGB(x - minX, maxY - 1 - y, r << 16 | g << 8 | b);
			}
		}

		ImageIO.write(img, "png", new File(args[1]));
		System.out.println("Wrote " + args[1]);
	}

	private static int sampleHeight(Map<Integer, short[]> heights, int x, int y, int fallback)
	{
		short[] h = heights.get((x >> 6) << 8 | (y >> 6));
		return h == null ? fallback : h[(x & 63) * 64 + (y & 63)];
	}
}
