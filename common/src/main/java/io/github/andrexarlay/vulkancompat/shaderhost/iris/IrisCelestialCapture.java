package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.rtx.WorldTargetManager;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.MoonPhase;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/** Texture and game-supplied poses for the textured sky drawn in this world frame. */
public final class IrisCelestialCapture {
    private static final Identifier SUN = Identifier.withDefaultNamespace("sun");
    private static final int SUN_STAGE = IrisStandardMacros.RENDER_STAGES.indexOf("SUN");
    private static final int MOON_STAGE = IrisStandardMacros.RENDER_STAGES.indexOf("MOON");
    private static final int STARS_STAGE = IrisStandardMacros.RENDER_STAGES.indexOf("STARS");
    private static final int[] QUAD_INDICES = {0, 1, 2, 2, 3, 0};

    private record Body(Matrix4f pose, TextureAtlasSprite sprite, float brightness, float size, int stage) {}
    private record Stars(float[] positions, Matrix4f pose, float brightness) {}
    record Frame(IrisGeometrySource.Mesh mesh, long atlasView) {}

    private static boolean enabled;
    private static TextureAtlas atlas;
    private static Body sun;
    private static Body moon;
    private static Stars stars;

    private IrisCelestialCapture() {}

    static void beginFrame(boolean capture) {
        enabled = capture;
        atlas = null;
        sun = null;
        moon = null;
        stars = null;
    }

    public static void captureSun(TextureAtlas texture, Matrix4fc pose, float brightness) {
        if (!enabled) return;
        atlas = texture;
        sun = new Body(new Matrix4f(pose), texture.getSprite(SUN), brightness, 30f, SUN_STAGE);
    }

    public static void captureMoon(TextureAtlas texture, Matrix4fc pose, float brightness, MoonPhase phase) {
        if (!enabled) return;
        atlas = texture;
        var sprite = texture.getSprite(Identifier.withDefaultNamespace("moon/" + phase.getSerializedName()));
        moon = new Body(new Matrix4f(pose), sprite, brightness, 20f, MOON_STAGE);
    }

    public static void captureStars(float[] positions, Matrix4fc pose, float brightness) {
        if (enabled && positions != null && positions.length != 0) {
            stars = new Stars(positions, new Matrix4f(pose), brightness);
        }
    }

    static IrisGeometrySource.Mesh buildStars(IrisPackSettings settings, float sunPathRotation) {
        if (stars == null || !settings.rendersStars()) return null;
        var model = tilt(sunPathRotation).mul(stars.pose);
        var point = new Vector3f();
        int vertexCount = stars.positions.length / 3;
        float[] vertices = new float[vertexCount * IrisGeometrySource.STRIDE_FLOATS];
        int[] indices = new int[(vertexCount / 4) * QUAD_INDICES.length];
        for (int vertex = 0; vertex < vertexCount; vertex++) {
            int source = vertex * 3;
            int at = vertex * IrisGeometrySource.STRIDE_FLOATS;
            model.transformPosition(stars.positions[source], stars.positions[source + 1], stars.positions[source + 2], point);
            vertices[at] = point.x;
            vertices[at + 1] = point.y;
            vertices[at + 2] = point.z;
            for (int color = 3; color <= 6; color++) vertices[at + color] = stars.brightness;
        }
        for (int i = 0; i < indices.length; i++) {
            indices[i] = (i / QUAD_INDICES.length) * 4 + QUAD_INDICES[i % QUAD_INDICES.length];
        }
        var draw = new IrisGeometrySource.StageDraw(new IrisGeometrySource.IndexRange(0, indices.length), STARS_STAGE);
        return new IrisGeometrySource.Mesh(vertices, indices, IrisGeometrySource.STRIDE_FLOATS,
            0f, 0f, 0f, List.of(), List.of(), List.of(draw));
    }

    static Frame build(IrisPackSettings settings, float sunPathRotation) {
        if (atlas == null) return null;
        long view = WorldTargetManager.extractVkImageView(atlas.getTextureView());
        if (view == 0L) return null;
        var bodies = new ArrayList<Body>(2);
        if (sun != null && settings.rendersSun()) bodies.add(sun);
        if (moon != null && settings.rendersMoon()) bodies.add(moon);
        if (bodies.isEmpty()) return null;

        float[] vertices = new float[bodies.size() * 4 * IrisGeometrySource.STRIDE_FLOATS];
        int[] indices = new int[bodies.size() * QUAD_INDICES.length];
        var draws = new ArrayList<IrisGeometrySource.StageDraw>(bodies.size());
        var tilt = tilt(sunPathRotation);
        for (int i = 0; i < bodies.size(); i++) {
            Body body = bodies.get(i);
            var model = new Matrix4f(tilt).mul(body.pose).translate(0f, 100f, 0f)
                .scale(body.size, 1f, body.size);
            appendBody(vertices, i * 4, body, model);
            int first = i * QUAD_INDICES.length;
            for (int j = 0; j < QUAD_INDICES.length; j++) indices[first + j] = i * 4 + QUAD_INDICES[j];
            draws.add(new IrisGeometrySource.StageDraw(new IrisGeometrySource.IndexRange(first, QUAD_INDICES.length), body.stage));
        }
        return new Frame(new IrisGeometrySource.Mesh(vertices, indices, IrisGeometrySource.STRIDE_FLOATS,
            0f, 0f, 0f, List.of(), List.of(), List.copyOf(draws)), view);
    }

    private static Matrix4f tilt(float sunPathRotation) {
        return new Matrix4f().rotateY((float) (-Math.PI / 2))
            .rotateZ((float) Math.toRadians(sunPathRotation)).rotateY((float) (Math.PI / 2));
    }

    private static void appendBody(float[] vertices, int firstVertex, Body body, Matrix4f model) {
        var point = new Vector3f();
        // Minecraft gives each moon phase a half-turn in the atlas UVs.
        boolean rotateTexture = body.stage == MOON_STAGE;
        for (int i = 0; i < 4; i++) {
            boolean right = i == 1 || i == 2;
            boolean bottom = i >= 2;
            model.transformPosition(right ? 1f : -1f, 0f, bottom ? 1f : -1f, point);
            int at = (firstVertex + i) * IrisGeometrySource.STRIDE_FLOATS;
            vertices[at] = point.x;
            vertices[at + 1] = point.y;
            vertices[at + 2] = point.z;
            vertices[at + 3] = 1f;
            vertices[at + 4] = 1f;
            vertices[at + 5] = 1f;
            vertices[at + 6] = body.brightness;
            vertices[at + 7] = right != rotateTexture ? body.sprite.getU1() : body.sprite.getU0();
            vertices[at + 8] = bottom != rotateTexture ? body.sprite.getV1() : body.sprite.getV0();
        }
    }
}
