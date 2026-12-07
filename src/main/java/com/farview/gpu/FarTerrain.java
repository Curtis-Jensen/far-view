package com.farview.gpu;

import com.farview.gpu.template.Template;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Perspective;
import org.lwjgl.BufferUtils;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Draws low-detail terrain far past the normal scene, using heights and ground colors baked from
 * the game cache (see TerrainBaker). The mesh gets coarser in rings the further it is from the
 * player, and is rebuilt on a background thread when the player walks far enough.
 */
@Slf4j
class FarTerrain
{
	static final int MAX_FAR_VIEW_DISTANCE = 1500;

	static final File TERRAIN_FILE = new File(System.getProperty("user.home"), ".runelite/far-view/terrain.bin");
	private static final int TERRAIN_MAGIC = 0x46565431; // "FVT1"

	// Each ring doubles the tile step of the one inside it. Half-widths are in tiles from the mesh center.
	private static final int[] RING_STEP = {2, 4, 8, 16, 32, 64};
	private static final int[] RING_HALF_WIDTH = {128, 256, 512, 1024, 2048, 4096};

	// Mesh center snaps to this grid so ring edges line up and the far land doesn't shimmer while walking
	private static final int CENTER_SNAP = 64;

	// Sink the far terrain a little so the detailed scene always wins where the two overlap
	private static final int SINK = 24;
	// Hanging strips under ring edges that hide the cracks between a fine ring and the coarse ring around it
	private static final int SKIRT_DEPTH = 512;

	// Keep the cut-out a bit inside the detailed scene's draw distance so no sky shows at the seam
	private static final int HOLE_MARGIN_TILES = 8;

	// x, y, z floats, rgb int, shade float
	private static final int VERTEX_BYTES = 5 * 4;

	private static final Shader FAR_PROGRAM = new Shader()
		.add(GL_VERTEX_SHADER, "farvert.glsl")
		.add(GL_FRAGMENT_SHADER, "farfrag.glsl");

	private final ExecutorService builder = Executors.newSingleThreadExecutor(r ->
	{
		Thread t = new Thread(r, "Far View mesh builder");
		t.setDaemon(true);
		return t;
	});

	// region id -> heights / colors, indexed [x * 64 + y]
	private volatile Map<Integer, short[]> regionHeights;
	private volatile Map<Integer, int[]> regionColors;

	private int program;
	private int uniWorldProj;
	private int uniMeshOffset;
	private int uniFarViewDistance;
	private int uniHazeStrength;
	private int uniFogColor;
	private int uniSceneRect;
	private int uniHoleCircle;
	private int uniBlockMain;

	private int vao;
	private int vbo;
	private int vertexCount;

	// What the uploaded mesh was built for
	private int meshCenterX = Integer.MIN_VALUE;
	private int meshCenterY = Integer.MIN_VALUE;
	private int meshDistance;

	// A mesh finished on the builder thread, waiting to be uploaded on the GL thread
	private volatile BuiltMesh pendingMesh;
	private volatile boolean building;

	private static class BuiltMesh
	{
		int centerX, centerY, distance;
		ByteBuffer vertices;
		int vertexCount;
	}

	void loadTerrainAsync()
	{
		builder.submit(() ->
		{
			if (!TERRAIN_FILE.exists())
			{
				log.warn("Far View: no terrain file at {}. Run ./gradlew bakeTerrain in the far-view project.", TERRAIN_FILE);
				return;
			}

			try
			{
				loadTerrain();
			}
			catch (IOException e)
			{
				log.error("Far View: unable to read terrain file", e);
			}
		});
	}

	private void loadTerrain() throws IOException
	{
		Map<Integer, short[]> heights = new HashMap<>();
		Map<Integer, int[]> colors = new HashMap<>();

		try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new FileInputStream(TERRAIN_FILE)))))
		{
			if (in.readInt() != TERRAIN_MAGIC)
			{
				throw new IOException("not a Far View terrain file");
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

		regionColors = colors;
		regionHeights = heights;
		log.info("Far View: loaded {} terrain regions", heights.size());
	}

	void initGl(Template template, int vaoForValidation)
	{
		// macOS core profile won't validate a program unless some VAO is bound
		glBindVertexArray(vaoForValidation);
		program = FAR_PROGRAM.compile(template);
		glBindVertexArray(0);

		uniWorldProj = glGetUniformLocation(program, "worldProj");
		uniMeshOffset = glGetUniformLocation(program, "meshOffset");
		uniFarViewDistance = glGetUniformLocation(program, "farViewDistance");
		uniHazeStrength = glGetUniformLocation(program, "hazeStrength");
		uniFogColor = glGetUniformLocation(program, "fogColor");
		uniSceneRect = glGetUniformLocation(program, "sceneRect");
		uniHoleCircle = glGetUniformLocation(program, "holeCircle");
		uniBlockMain = glGetUniformBlockIndex(program, "uniforms");

		vao = glGenVertexArrays();
		vbo = glGenBuffers();

		glBindVertexArray(vao);
		glBindBuffer(GL_ARRAY_BUFFER, vbo);
		glEnableVertexAttribArray(0);
		glVertexAttribPointer(0, 3, GL_FLOAT, false, VERTEX_BYTES, 0);
		glEnableVertexAttribArray(1);
		glVertexAttribIPointer(1, 1, GL_INT, VERTEX_BYTES, 12);
		glEnableVertexAttribArray(2);
		glVertexAttribPointer(2, 1, GL_FLOAT, false, VERTEX_BYTES, 16);
		glBindBuffer(GL_ARRAY_BUFFER, 0);
		glBindVertexArray(0);

		// Force a rebuild for the new buffer
		meshCenterX = meshCenterY = Integer.MIN_VALUE;
		vertexCount = 0;
	}

	void destroyGl()
	{
		if (program != 0)
		{
			glDeleteProgram(program);
			program = 0;
		}
		if (vbo != 0)
		{
			glDeleteBuffers(vbo);
			vbo = 0;
		}
		if (vao != 0)
		{
			glDeleteVertexArrays(vao);
			vao = 0;
		}
		vertexCount = 0;
	}

	void shutdown()
	{
		builder.shutdownNow();
	}

	/**
	 * Draws the far terrain into the current framebuffer. Call after the sky and before the scene,
	 * with the scene's projection matrix and the uniforms block already bound.
	 *
	 * @param playerWorldX player's world tile, used to center the mesh
	 * @param sceneBaseX   world tile at local coordinate 0 of the scene
	 * @param sceneRect    west, south, east, north edges of the detailed scene in local units
	 * @param drawDistance detailed scene draw distance in local units
	 */
	void draw(float[] projectionMatrix, int playerWorldX, int playerWorldY, int sceneBaseX, int sceneBaseY,
		float cameraX, float cameraZ, float[] sceneRect, int drawDistance,
		int farViewTiles, float hazeStrength, int skyColor)
	{
		if (program == 0 || regionHeights == null)
		{
			return;
		}

		uploadPendingMesh();

		int centerX = Math.floorDiv(playerWorldX, CENTER_SNAP) * CENTER_SNAP;
		int centerY = Math.floorDiv(playerWorldY, CENTER_SNAP) * CENTER_SNAP;
		if ((centerX != meshCenterX || centerY != meshCenterY || farViewTiles != meshDistance) && !building)
		{
			requestBuild(centerX, centerY, farViewTiles);
		}

		if (vertexCount == 0)
		{
			return;
		}

		glUseProgram(program);
		glUniformBlockBinding(program, uniBlockMain, 0);
		glUniformMatrix4fv(uniWorldProj, false, projectionMatrix);
		glUniform3f(uniMeshOffset,
			(meshCenterX - sceneBaseX) * (float) Perspective.LOCAL_TILE_SIZE,
			0,
			(meshCenterY - sceneBaseY) * (float) Perspective.LOCAL_TILE_SIZE);
		glUniform1f(uniFarViewDistance, farViewTiles * (float) Perspective.LOCAL_TILE_SIZE);
		glUniform1f(uniHazeStrength, hazeStrength);
		glUniform4f(uniFogColor, (skyColor >> 16 & 0xFF) / 255f, (skyColor >> 8 & 0xFF) / 255f, (skyColor & 0xFF) / 255f, 1f);
		glUniform4f(uniSceneRect, sceneRect[0], sceneRect[1], sceneRect[2], sceneRect[3]);
		glUniform3f(uniHoleCircle, cameraX, cameraZ,
			Math.max(0, drawDistance - HOLE_MARGIN_TILES * Perspective.LOCAL_TILE_SIZE));

		// Skirts face both ways, so don't cull
		glDisable(GL_CULL_FACE);
		glDisable(GL_BLEND);

		glBindVertexArray(vao);
		glDrawArrays(GL_TRIANGLES, 0, vertexCount);
		glBindVertexArray(0);

		glEnable(GL_BLEND);
		glEnable(GL_CULL_FACE);
	}

	private void uploadPendingMesh()
	{
		BuiltMesh mesh = pendingMesh;
		if (mesh == null)
		{
			return;
		}
		pendingMesh = null;

		glBindBuffer(GL_ARRAY_BUFFER, vbo);
		glBufferData(GL_ARRAY_BUFFER, mesh.vertices, GL_STATIC_DRAW);
		glBindBuffer(GL_ARRAY_BUFFER, 0);

		vertexCount = mesh.vertexCount;
		meshCenterX = mesh.centerX;
		meshCenterY = mesh.centerY;
		meshDistance = mesh.distance;
	}

	private void requestBuild(int centerX, int centerY, int distance)
	{
		building = true;
		builder.submit(() ->
		{
			try
			{
				pendingMesh = buildMesh(centerX, centerY, distance);
			}
			catch (Throwable t)
			{
				log.error("Far View: mesh build failed", t);
			}
			finally
			{
				building = false;
			}
		});
	}

	private BuiltMesh buildMesh(int centerX, int centerY, int distance)
	{
		MeshWriter w = new MeshWriter();

		for (int ring = 0; ring < RING_STEP.length; ring++)
		{
			int step = RING_STEP[ring];
			int inner = ring == 0 ? 0 : RING_HALF_WIDTH[ring - 1];
			if (inner >= distance)
			{
				break;
			}
			int outer = Math.min(RING_HALF_WIDTH[ring], roundUp(distance, step));

			for (int gx = -outer; gx < outer; gx += step)
			{
				for (int gy = -outer; gy < outer; gy += step)
				{
					boolean insideInner = gx >= -inner && gx + step <= inner && gy >= -inner && gy + step <= inner;
					if (insideInner || nearestDistance(gx, gy, step) > distance)
					{
						continue;
					}
					addCell(w, centerX, centerY, gx, gy, step);
				}
			}

			if (ring > 0)
			{
				addSkirts(w, centerX, centerY, inner, step, distance);
			}
		}

		BuiltMesh mesh = new BuiltMesh();
		mesh.centerX = centerX;
		mesh.centerY = centerY;
		mesh.distance = distance;
		mesh.vertexCount = w.vertexCount;
		mesh.vertices = w.finish();
		log.debug("Far View: built {} vertices around {},{}", mesh.vertexCount, centerX, centerY);
		return mesh;
	}

	private static int roundUp(int value, int step)
	{
		return (value + step - 1) / step * step;
	}

	// Closest distance from the mesh center to any point of the cell, in tiles
	private static double nearestDistance(int gx, int gy, int step)
	{
		int dx = Math.max(0, Math.max(gx, -(gx + step)));
		int dy = Math.max(0, Math.max(gy, -(gy + step)));
		return Math.sqrt((double) dx * dx + (double) dy * dy);
	}

	private void addCell(MeshWriter w, int centerX, int centerY, int gx, int gy, int step)
	{
		int x0 = centerX + gx, y0 = centerY + gy;
		int x1 = x0 + step, y1 = y0 + step;

		// Skip cells that touch missing map, like the void past the edge of the world
		if (color(x0, y0, step) == 0 || color(x1, y0, step) == 0 || color(x0, y1, step) == 0 || color(x1, y1, step) == 0)
		{
			return;
		}

		vertex(w, centerX, centerY, x0, y0, step, 0);
		vertex(w, centerX, centerY, x1, y0, step, 0);
		vertex(w, centerX, centerY, x1, y1, step, 0);

		vertex(w, centerX, centerY, x0, y0, step, 0);
		vertex(w, centerX, centerY, x1, y1, step, 0);
		vertex(w, centerX, centerY, x0, y1, step, 0);
	}

	// Vertical strips hanging down along a ring's inner edge
	private void addSkirts(MeshWriter w, int centerX, int centerY, int half, int step, int distance)
	{
		for (int t = -half; t < half; t += step)
		{
			skirt(w, centerX, centerY, t, -half, t + step, -half, step, distance); // south edge
			skirt(w, centerX, centerY, t, half, t + step, half, step, distance); // north edge
			skirt(w, centerX, centerY, -half, t, -half, t + step, step, distance); // west edge
			skirt(w, centerX, centerY, half, t, half, t + step, step, distance); // east edge
		}
	}

	private void skirt(MeshWriter w, int centerX, int centerY, int ax, int ay, int bx, int by, int step, int distance)
	{
		if (Math.sqrt((double) ax * ax + (double) ay * ay) > distance + step)
		{
			return;
		}

		int x0 = centerX + ax, y0 = centerY + ay;
		int x1 = centerX + bx, y1 = centerY + by;
		if (color(x0, y0, step) == 0 || color(x1, y1, step) == 0)
		{
			return;
		}

		vertex(w, centerX, centerY, x0, y0, step, 0);
		vertex(w, centerX, centerY, x1, y1, step, 0);
		vertex(w, centerX, centerY, x1, y1, step, SKIRT_DEPTH);

		vertex(w, centerX, centerY, x0, y0, step, 0);
		vertex(w, centerX, centerY, x1, y1, step, SKIRT_DEPTH);
		vertex(w, centerX, centerY, x0, y0, step, SKIRT_DEPTH);
	}

	private void vertex(MeshWriter w, int centerX, int centerY, int x, int y, int step, int drop)
	{
		int h = height(x, y);
		w.put((x - centerX) * Perspective.LOCAL_TILE_SIZE, h + SINK + drop, (y - centerY) * Perspective.LOCAL_TILE_SIZE,
			color(x, y, step), shade(x, y, step));
	}

	/**
	 * Simple sun lighting from the slope around a vertex. Heights grow more negative going up,
	 * so the up-hill direction is flipped.
	 */
	private float shade(int x, int y, int step)
	{
		float span = 2f * step * Perspective.LOCAL_TILE_SIZE;
		float slopeX = (height(x - step, y) - height(x + step, y)) / span; // rise going east
		float slopeY = (height(x, y - step) - height(x, y + step)) / span; // rise going north

		// Normal of the surface (east, up, north), light coming from the north-west and above
		float nx = -slopeX, ny = 1f, nz = -slopeY;
		float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
		float lx = -0.5f, ly = 0.8f, lz = 0.35f;
		float llen = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
		float dot = (nx * lx + ny * ly + nz * lz) / (len * llen);

		return 0.45f + 0.65f * Math.max(0f, dot);
	}

	private int height(int x, int y)
	{
		short[] h = regionHeights.get(regionId(x, y));
		return h == null ? 0 : h[(x & 63) * 64 + (y & 63)];
	}

	/**
	 * Average ground color over the area a coarse vertex stands for, so far-away land keeps its
	 * overall color instead of flickering between single tiles. 0 means no ground at all.
	 */
	private int color(int x, int y, int step)
	{
		int stride = Math.max(1, step / 4);
		int half = step / 2;
		int r = 0, g = 0, b = 0, count = 0;
		boolean any = false;

		for (int sx = x - half; sx < x - half + step; sx += stride)
		{
			for (int sy = y - half; sy < y - half + step; sy += stride)
			{
				int[] c = regionColors.get(regionId(sx, sy));
				if (c == null)
				{
					continue;
				}
				int rgb = c[(sx & 63) * 64 + (sy & 63)];
				if (rgb == 0)
				{
					continue;
				}
				r += rgb >> 16 & 0xFF;
				g += rgb >> 8 & 0xFF;
				b += rgb & 0xFF;
				count++;
				any = true;
			}
		}

		if (!any)
		{
			// The exact tile might still have ground when the sample grid missed it
			int[] c = regionColors.get(regionId(x, y));
			return c == null ? 0 : c[(x & 63) * 64 + (y & 63)];
		}
		return (r / count) << 16 | (g / count) << 8 | (b / count);
	}

	private static int regionId(int x, int y)
	{
		return (x >> 6) << 8 | (y >> 6);
	}

	private static class MeshWriter
	{
		private ByteBuffer buf = BufferUtils.createByteBuffer(1 << 20);
		int vertexCount;

		void put(float x, float y, float z, int rgb, float shade)
		{
			if (buf.remaining() < VERTEX_BYTES)
			{
				ByteBuffer bigger = BufferUtils.createByteBuffer(buf.capacity() * 2);
				buf.flip();
				bigger.put(buf);
				buf = bigger;
			}
			buf.putFloat(x).putFloat(y).putFloat(z).putInt(rgb).putFloat(shade);
			vertexCount++;
		}

		ByteBuffer finish()
		{
			buf.flip();
			return buf;
		}
	}
}
