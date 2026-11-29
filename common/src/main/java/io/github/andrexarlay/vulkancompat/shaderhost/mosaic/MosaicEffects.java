package io.github.andrexarlay.vulkancompat.shaderhost.mosaic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Built-in post effects. Each one is an ordinary {@link MosaicFunction} with readable GLSL, so it is inserted like any
 * node, and an author can open its code, learn from it and change it (a changed body is simply their own node).
 * Node code may call the helpers every generated shader provides: {@code mosaicScene(uv)} (world color),
 * {@code mosaicDepth(uv)} (primary-ray distance, 1e6 = sky), {@code mosaicTrace(origin, dir, tMax)} (hit distance or
 * -1), {@code mosaicShadow(origin, dir)} (1 = unblocked), {@code mosaicEye()}, {@code mosaicViewDir(uv)} and the
 * {@code frame} block (timing.x = seconds, viewSize.xy = pixels, viewSize.zw = one pixel in uv).
 */
public final class MosaicEffects {

    private MosaicEffects() {}

    private static final Map<String, MosaicFunction> ALL = new LinkedHashMap<>();
    private static final Map<String, String> LEGACY_GLSL = legacyGlsl();

    private static void add(String signature, String label, String help, String body) {
        add("Effects", signature, label, help, body);
    }

    private static void add(String category, String signature, String label, String help, String body) {
        // the body is Slang (what the game and the preview compile); GLSL for the legacy mode is derived from it
        MosaicFunction f = MosaicFunction.parseSignature(signature, body);
        String glsl = LEGACY_GLSL.containsKey(f.name()) ? LEGACY_GLSL.get(f.name()) : MosaicSlang.toGlsl(body);
        ALL.put(f.name(), new MosaicFunction(f.name(), label, category, help, f.params(), f.output(), glsl, body));
    }


    /** GLSL for the legacy mode where the automatic Slang-to-GLSL translation does not apply (matrix products, vector-scalar comparisons). */
    private static Map<String, String> legacyGlsl() { return Map.of("rtReflections", """
        float m = mosaicHitMaterial(uv);
        if (mosaicDepth(uv) >= 1.0e5 || (material >= 0.0 && m != floor(material + 0.5))) return color;
        vec3 n = mosaicNormal(uv), v = mosaicViewDir(uv);
        vec3 r = reflect(v, n), p = mosaicHitPos(uv) + n * bias;
        float t = mosaicTrace(p, r, maxDistance);
        vec3 refl = mosaicSky(r);
        if (t >= 0.0) {
            vec4 clip = frame.projection * (frame.modelView * vec4(p + r * t, 1.0));
            vec2 suv = clip.xy / clip.w * 0.5 + 0.5;
            refl = (clip.w > 0.0 && all(greaterThanEqual(suv, vec2(0.0))) && all(lessThanEqual(suv, vec2(1.0))))
                ? mosaicScene(suv).rgb : color.rgb * offscreen;
        }
        float fres = f0 + (1.0 - f0) * pow(1.0 - max(dot(-v, n), 0.0), 5.0);
        return vec4(mix(color.rgb, refl, clamp(amount + fres, 0.0, 1.0) * amount * 2.0), color.a);""", "godRays", """
        vec3 L = mosaicSunDir();
        if (L.y <= 0.0) return color;
        vec4 clip = frame.projection * (frame.modelView * vec4(L, 0.0));
        if (clip.w <= 0.0) return color;
        vec2 sun = clip.xy / clip.w * 0.5 + 0.5;
        int k = int(clamp(samples, 4.0, 64.0));
        vec2 step = (sun - uv) / float(k);
        vec2 q = uv;
        float w = 1.0, sum = 0.0;
        for (int i = 0; i < 64; i++) {
            if (i >= k) break;
            q += step;
            if (mosaicDepth(clamp(q, 0.0, 1.0)) >= 1.0e5) sum += w;
            w *= decay;
        }
        float edge = clamp(1.0 - length((sun - 0.5) * edgeFalloff), 0.0, 1.0);
        vec3 light = shaftColor * sum / float(k) * strength * edge * clamp(L.y * sunHeightFade, 0.0, 1.0);
        return vec4(color.rgb + light, color.a);"""); }

    // ---------------------------------------------------------------- post effects
    static {
        add("float4 vignette(float4 color, float2 uv, float strength = 0.35, float radius = 0.95, float softness = 0.6, float3 tint = float3(0.0))", "Vignette",
            "Darkens (or tints) the corners of the screen: radius where it starts, softness of the edge.", """
            float v = smoothstep(radius, radius - softness, length(uv - 0.5) * 1.4142);
            return float4(lerp(lerp(color.rgb, tint, strength), color.rgb, v), color.a);""");
        add("float4 colorGrade(float4 color, float exposure = 0, float contrast = 1, float saturation = 1, float3 tint = 1, float pivot = 0.18, float3 lift = float3(0.0), float3 gain = float3(1.0))",
            "Color grade", "Exposure (stops), contrast around a pivot grey, saturation, tint, lift (shadows) and gain (highlights).", """
            float3 c = color.rgb * exp2(exposure) * tint;
            c = (c - pivot) * contrast + pivot;
            float l = dot(c, float3(0.2126, 0.7152, 0.0722));
            c = lerp(float3(l), c, saturation);
            c = c * gain + lift * (1.0 - c);
            return float4(max(c, 0.0), color.a);""");
        add("float4 filmGrain(float4 color, float2 uv, float amount = 0.05, float speed = 61, float size = 1, float colored = 0)", "Film grain",
            "Animated noise like film grain: amount, how fast it changes, grain size in pixels, colour grain (0 grey .. 1 colour).", """
            float2 p = floor(uv * frame.viewSize.xy / max(size, 1.0)) + frame.timing.x * speed;
            float n = frac(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453);
            float3 nc = float3(n, frac(n * 7.13), frac(n * 13.7));
            return float4(color.rgb + (lerp(float3(n), nc, colored) - 0.5) * amount, color.a);""");
        add("float4 chromaticAberration(float2 uv, float amount = 0.004, float2 center = float2(0.5))", "Chromatic aberration",
            "Splits red and blue away from a centre, like a cheap lens.", """
            float2 d = (uv - center) * amount * 2.0;
            return float4(mosaicScene(uv + d).r, mosaicScene(uv).g, mosaicScene(uv - d).b, 1.0);""");
        add("float4 sharpen(float2 uv, float amount = 0.5, float radius = 1)", "Sharpen",
            "Boosts edges with a 5-tap unsharp mask of the world image; radius in pixels.", """
            float2 px = frame.viewSize.zw * radius;
            float4 c = mosaicScene(uv);
            float4 n = mosaicScene(uv + float2(px.x, 0.0)) + mosaicScene(uv - float2(px.x, 0.0))
                   + mosaicScene(uv + float2(0.0, px.y)) + mosaicScene(uv - float2(0.0, px.y));
            return float4(max(c.rgb + (c.rgb * 4.0 - n.rgb) * amount, 0.0), c.a);""");
        add("float4 depthFog(float4 color, float2 uv, float3 fogColor = float3(0.62, 0.72, 0.85), float start = 16, float end = 160, float density = 1, float skyAmount = 0)",
            "Distance fog", "Fades distant blocks into a fog colour between start and end (blocks); density scales it, skyAmount fogs the sky too.", """
            float d = mosaicDepth(uv);
            bool cloud = d < 1.0e5 && mosaicHitMaterial(uv) < 1.0 && mosaicWorldPos(uv).y > 160.0; // the game's clouds belong to the sky
            float f = d >= 1.0e5 || cloud ? skyAmount : clamp(smoothstep(start, end, d) * density, 0.0, 1.0);
            return float4(lerp(color.rgb, fogColor, f), color.a);""");
        add("float4 posterize(float4 color, float steps = 6)", "Posterize",
            "Reduces colours to a few bands (comic / toon look).", """
            return float4(floor(color.rgb * steps + 0.5) / steps, color.a);""");
        add("float4 scanlines(float4 color, float2 uv, float strength = 0.25, float density = 1, float speed = 0)", "Scanlines",
            "Horizontal CRT lines: density per pixel row, speed scrolls them.", """
            float s = 0.5 + 0.5 * sin((uv.y * frame.viewSize.y + frame.timing.x * speed) * 3.14159 * density);
            return float4(color.rgb * (1.0 - strength * s), color.a);""");
        add("float4 depthOutline(float4 color, float2 uv, float3 lineColor = float3(0.0), float threshold = 0.08, float width = 1, float maxDistance = 1000)", "Outline",
            "Draws lines where the distance jumps (block silhouettes): threshold relative to distance, width in pixels.", """
            float2 px = frame.viewSize.zw * width;
            float d = min(mosaicDepth(uv), maxDistance);
            float dx = abs(min(mosaicDepth(uv + float2(px.x, 0.0)), maxDistance) - d) + abs(min(mosaicDepth(uv - float2(px.x, 0.0)), maxDistance) - d);
            float dy = abs(min(mosaicDepth(uv + float2(0.0, px.y)), maxDistance) - d) + abs(min(mosaicDepth(uv - float2(0.0, px.y)), maxDistance) - d);
            float edge = step(threshold * max(d, 1.0), dx + dy);
            return float4(lerp(color.rgb, lineColor, edge), color.a);""");
        add("float4 glow(float4 color, float2 uv, float threshold = 1, float intensity = 0.4, float radius = 6, float3 tint = float3(1.0))", "Glow",
            "Cheap bloom: bright areas above the threshold bleed light around them (8 taps, radius in pixels).", """
            float2 px = frame.viewSize.zw * radius;
            float3 acc = float3(0.0);
            for (int i = 0; i < 8; i++) {
                float a = float(i) * 0.785398;
                acc += max(mosaicScene(uv + float2(cos(a), sin(a)) * px).rgb - threshold, 0.0);
            }
            return float4(color.rgb + acc / 8.0 * intensity * tint, color.a);""");
        add("float4 heatHaze(float2 uv, float amount = 0.002, float speed = 2, float frequency = 40)", "Heat haze",
            "Wobbles the image like hot air: amount, speed and how dense the ripples are.", """
            float t = frame.timing.x * speed;
            float2 o = float2(sin(uv.y * frequency + t), cos(uv.x * frequency * 0.875 + t * 1.3)) * amount;
            return mosaicScene(uv + o);""");
        add("float4 skyShadow(float4 color, float2 uv, float darkness = 0.45, float3 skyDirection = float3(0.32, 0.90, 0.28), float bias = 0.01)",
            "Sky shadow (ray traced)", "Traces one ray per pixel toward the sky direction and darkens what is blocked.", """
            float t = mosaicDepth(uv);
            if (t >= 1.0e5) return color;
            float3 p = mosaicEye() + mosaicViewDir(uv) * (t - bias);
            float lit = mosaicShadow(p, normalize(skyDirection));
            return float4(color.rgb * lerp(1.0 - darkness, 1.0, lit), color.a);""");
    }

    // ---------------------------------------------------------------- water
    static {
        add("float4 waterColor(float4 color, float2 uv, float3 deepColor = float3(0.02, 0.16, 0.22), float clarity = 3, float tint = 0.6, float3 shallowColor = float3(0.55, 0.85, 0.95))",
            "Water color", "Absorbs light by how much water the view crosses: shallow water keeps the shallow tint, deep water"
                + " turns to the deep colour; clarity in blocks.", """
            float d = mosaicWaterDepth(uv);
            if (d <= 0.0) return color;
            float keep = exp(-d / max(clarity, 0.01));
            float3 absorbed = color.rgb * lerp(float3(1.0), shallowColor, tint) * keep;
            return float4(absorbed + deepColor * (1.0 - keep), color.a);""");
        add("float4 underwater(float4 color, float2 uv, float3 fogColor = float3(0.04, 0.22, 0.32), float density = 0.09, float wobble = 0.003, float3 tint = float3(0.6, 0.9, 1.0), float speed = 2, float maxDistance = 200)",
            "Underwater", "While the camera is in water: wobble, a tint and fog by distance.", """
            if (mosaicUnderwater() < 0.5) return color;
            float t = frame.timing.x * speed * 0.5;
            float2 w = uv + float2(sin(uv.y * 30.0 + t * 2.0), cos(uv.x * 25.0 + t * 1.7)) * wobble;
            float4 c = mosaicScene(w);
            float f = 1.0 - exp(-min(mosaicDepth(w), maxDistance) * density);
            return float4(lerp(c.rgb * tint, fogColor, f), c.a);""");
        add("float4 caustics(float4 color, float2 uv, float strength = 0.4, float scale = 1, float speed = 0.8, float sharpness = 4, float waterAbove = 0.6)",
            "Water caustics", "Animated light ripples on blocks that lie under water: scale, speed, how sharp the lines are,"
                + " how far above the surface water is looked for (blocks).", """
            float t = mosaicDepth(uv);
            if (t >= 1.0e5) return color;
            float3 rel = mosaicEye() + mosaicViewDir(uv) * t;
            if (mosaicMaterialAt(rel + float3(0.0, waterAbove, 0.0)) != 1.0) return color;
            float2 p = (frame.cameraPosition.xz + rel.xz) * 1.7 * scale;
            float tm = frame.timing.x * speed, c = 0.0;
            for (int i = 0; i < 3; i++) {
                p = p * 1.31 + float2(sin(p.y + tm), cos(p.x - tm));
                c += abs(sin(p.x) * cos(p.y));
            }
            c = pow(clamp(1.0 - c / 3.0, 0.0, 1.0), sharpness);
            return float4(color.rgb * (1.0 + c * strength * 4.0), color.a);""");
        add("float4 waterSparkle(float4 color, float2 uv, float strength = 0.6, float density = 0.015, float size = 6, float speed = 4, float3 tint = float3(1.0))",
            "Water sparkle", "Twinkling glints on the water surface: how many (density), their size per block, how fast they change.", """
            if (mosaicWaterDepth(uv) <= 0.0 || mosaicUnderwater() > 0.5) return color;
            float3 w = mosaicWorldPos(uv);
            float n = frac(sin(dot(floor(w.xz * size) + floor(frame.timing.x * speed), float2(12.9898, 78.233))) * 43758.5453);
            return float4(color.rgb + step(1.0 - density, n) * strength * tint, color.a);""");
    }

    // ---------------------------------------------------------------- world looks
    static {
        add("float4 caveDarkness(float4 color, float2 uv, float strength = 0.6, float torchProtect = 1)", "Cave darkness",
            "Darkens surfaces the sky cannot reach; torchProtect = how much block light keeps them lit.", """
            float sky = mosaicHitSkyLight(uv), lamp = mosaicHitBlockLight(uv);
            float dark = (1.0 - sky) * (1.0 - lamp * torchProtect);
            return float4(color.rgb * (1.0 - strength * dark), color.a);""");
        add("float4 torchWarmth(float4 color, float2 uv, float3 warmColor = float3(1.0, 0.62, 0.3), float strength = 0.5, float boost = 1.4, float falloff = 2)",
            "Torch warmth", "Warms surfaces lit by torches, lamps and lava: colour, strength, extra brightness, falloff power of the light level.", """
            float lamp = pow(mosaicHitBlockLight(uv), falloff);
            return float4(color.rgb * lerp(float3(1.0), warmColor * boost, lamp * strength), color.a);""");
        add("float4 leafGlow(float4 color, float2 uv, float3 glowColor = float3(0.55, 0.85, 0.2), float strength = 0.35, float focus = 3, float material = 5)",
            "Leaf glow", "Leaves (or another material) let sunlight through when you look toward the sun: focus narrows the glow.", """
            if (mosaicHitMaterial(uv) != floor(material + 0.5)) return color;
            float toward = max(dot(mosaicViewDir(uv), mosaicSunDir()), 0.0);
            return float4(color.rgb + glowColor * pow(toward, focus) * strength * mosaicHitSkyLight(uv), color.a);""");
        add("float4 lavaHeat(float2 uv, float amount = 0.004, float reach = 6, float speed = 3, float frequency = 60)", "Lava heat",
            "Hot air wobble above and around lava: amount, reach in blocks, speed, ripple density.", """
            float lava = mosaicLavaDepth(uv) > 0.0 || mosaicHitMaterial(uv) == 2.0 ? 1.0 : mosaicHitBlockLight(uv);
            float t = frame.timing.x * speed;
            float2 o = float2(sin(uv.y * frequency + t), cos(uv.x * frequency * 0.83 + t * 1.2)) * amount * lava * smoothstep(reach, 0.0, min(mosaicDepth(uv), reach));
            return mosaicScene(uv + o);""");
        add("float4 snowSparkle(float4 color, float2 uv, float strength = 0.5, float density = 0.008, float size = 16, float speed = 2)", "Snow sparkle",
            "Tiny glints on snow and ice: how many, their size per block, how fast they change.", """
            float m = mosaicHitMaterial(uv);
            if (m != 9.0 && m != 10.0) return color;
            float3 w = mosaicWorldPos(uv);
            float n = frac(sin(dot(floor(w.xz * size + w.y * 7.0), float2(12.9898, 78.233)) + floor(frame.timing.x * speed)) * 43758.5453);
            return float4(color.rgb + step(1.0 - density, n) * strength, color.a);""");
        add("float4 materialTint(float4 color, float2 uv, float material = 5, float3 tint = float3(1.15, 1.0, 0.85), float amount = 1)",
            "Material tint", "Recolours one material class everywhere: 3 stone, 4 dirt, 5 leaves, 6 plants, 7 wood, 8 sand,"
                + " 9 snow, 10 ice, 11 glass, 12 metal, 13 lights.", """
            if (mosaicHitMaterial(uv) != floor(material + 0.5)) return color;
            return float4(lerp(color.rgb, color.rgb * tint, amount), color.a);""");
    }

    // ---------------------------------------------------------------- rendering: voxels, rays, paths
    static {
        add("Rendering", "float4 voxelRender(float2 uv, float shadows = 1, float maxDistance = 160, float shadowDistance = 64, float3 sunColor = float3(1.0, 0.95, 0.85), float skyAmbient = 0.55, float3 torchColor = float3(1.0, 0.7, 0.4), float torchStrength = 1.2, float glowStrength = 1.5, float surfaceOffset = 0.5, float texture = 0.22, float occlusion = 0.45, float3 waterColor = float3(0.1, 0.28, 0.5), float waterDensity = 0.35, float fogFrom = 0.6)",
            "Voxel render", "Renders the world volume by itself: block colours with a pixel texture (texture), sun with voxel shadows,"
                + " sky and torch light, corner shading (occlusion), water that deepens with depth, far blocks fading into the sky"
                + " from fogFrom of maxDistance. Works without hardware ray tracing.", """
            float3 o = mosaicEye(), d = mosaicViewDir(uv), n, n2;
            float m, m2;
            float t = mosaicVoxelTrace(o, d, maxDistance, n, m);
            float3 skyC = mosaicSky(d);
            if (t < 0.0) { // open sky, or water out to the horizon
                float wFar = mosaicMaterialPath(o, d, maxDistance, 1.0);
                return float4(wFar > 0.0 ? lerp(skyC, waterColor * skyC * 2.0, 0.7) : skyC, 1.0);
            }
            float3 p = o + d * t;
            float3 wpos = frame.cameraPosition.xyz + p;
            float3 albedo = mosaicAlbedo(m);
            // the game's textures are 16 x 16: every texel a little lighter or darker
            albedo *= 1.0 + texture * (mosaicHash31(floor((wpos - n * 0.01) * 16.0)) - 0.5) * 2.0;
            float sky = mosaicSkyLightAt(p + n * surfaceOffset), lamp = mosaicBlockLightAt(p + n * surfaceOffset);
            // corners: blocks beside the face darken its edges, like the game's smooth lighting
            float3 tu = abs(n.x) > 0.5 ? float3(0.0, 0.0, 1.0) : float3(1.0, 0.0, 0.0);
            float3 tv = abs(n.y) > 0.5 ? float3(0.0, 0.0, 1.0) : float3(0.0, 1.0, 0.0);
            float3 fp = frac(wpos), q = p + n * 0.5;
            float2 f = float2(dot(fp, tu), dot(fp, tv));
            float occ = 0.0;
            occ += (mosaicMaterialAt(q + tu) >= 3.0 ? 1.0 : 0.0) * smoothstep(0.4, 1.0, f.x);
            occ += (mosaicMaterialAt(q - tu) >= 3.0 ? 1.0 : 0.0) * smoothstep(0.6, 0.0, f.x);
            occ += (mosaicMaterialAt(q + tv) >= 3.0 ? 1.0 : 0.0) * smoothstep(0.4, 1.0, f.y);
            occ += (mosaicMaterialAt(q - tv) >= 3.0 ? 1.0 : 0.0) * smoothstep(0.6, 0.0, f.y);
            float ao = 1.0 - occlusion * clamp(occ, 0.0, 1.5) / 1.5;
            float3 L = mosaicSunDir();
            float ndl = max(dot(n, L), 0.0);
            float vis = (shadows > 0.5 && ndl > 0.0) ? (mosaicVoxelTrace(p + n * 0.01, L, shadowDistance, n2, m2) < 0.0 ? 1.0 : 0.0) : 1.0;
            float3 light = sunColor * ndl * vis * sky + mosaicSky(n) * skyAmbient * sky * ao + torchColor * lamp * lamp * torchStrength * ao;
            float3 c = albedo * light;
            if (m == 2.0 || m == 13.0) c += albedo * glowStrength;
            // water between the eye and the block: absorbs with depth
            float w = mosaicMaterialPath(o, d, t, 1.0);
            if (w > 0.0) c = lerp(c, waterColor * (0.35 + 0.65 * sky), 1.0 - exp(-w * waterDensity)) * 0.92 + waterColor * 0.08;
            c = lerp(c, skyC, smoothstep(maxDistance * fogFrom, maxDistance, t));
            return float4(c, 1.0);""");
        add("Rendering", "float4 voxelSunShadow(float4 color, float2 uv, float darkness = 0.55, float maxDistance = 64, float farShadowFrom = 40, float farShadowTo = 192, float bias = 0.03, float biasPerBlock = 0.004, float selfHit = 0.35, float moonStrength = 0.35, float horizonFade = 0.15, float sunAngularRadius = 0.02)",
            "Sun shadows (voxels)", "Shadows of the sun (the moon at night) through the world volume up to maxDistance, then the height field"
                + " from farShadowFrom to farShadowTo blocks for far hills and trees; bias pushes the start off the surface (more far away),"
                + " hits closer than selfHit are the pixel's own block. Works with every renderer; caves keep their own darkness.", """
            float t = mosaicDepth(uv);
            if (t >= 1.0e5) return color;
            if (mosaicHitMaterial(uv) < 1.0 && mosaicWorldPos(uv).y > 160.0) return color; // clouds: lit by the sky, not shadowed by blocks
            float3 n = mosaicNormal(uv), n2;
            float m2;
            float3 L = mosaicSunDir();
            float strength = L.y > 0.0 ? smoothstep(0.0, horizonFade, L.y) : moonStrength * smoothstep(0.0, horizonFade, -L.y);
            if (L.y < 0.0) L = -L;
            if (sunAngularRadius > 0.0) { // soft shadows: a point of the sun's disc, a new one every frame (TAA / Accumulate average them)
                float3 jh = mosaicHash33(float3(uv * frame.viewSize.xy, 0.0) + float3(frame.timing.z * 0.6180339, frame.timing.z * 0.4142135, 0.0));
                float3 jt = normalize(abs(L.y) < 0.99 ? cross(L, float3(0.0, 1.0, 0.0)) : cross(L, float3(1.0, 0.0, 0.0)));
                float3 jb = cross(L, jt);
                float ja = jh.y * 6.2831853, jr = sqrt(jh.x) * sunAngularRadius;
                L = normalize(L + (jt * cos(ja) + jb * sin(ja)) * jr);
            }
            float lit = 0.0;
            if (dot(n, L) > 0.0) {
                float3 p = mosaicEye() + mosaicViewDir(uv) * t + n * (bias + t * biasPerBlock);
                float h = mosaicVoxelTrace(p, L, maxDistance, n2, m2);
                lit = h >= selfHit ? 0.0 : mosaicFarShadow(p, L, t > farShadowFrom ? 1.5 : farShadowFrom, farShadowTo);
            }
            float k = darkness * strength * clamp(mosaicHitSkyLight(uv), 0.0, 1.0);
            return float4(color.rgb * lerp(1.0 - k, 1.0, lit), color.a);""");
        add("Rendering", "float4 ssao(float4 color, float2 uv, float radius = 1.2, float strength = 0.7, float samples = 10, float maxDarkening = 0.85, float angleBias = 0.05, float spread = 0.6)",
            "Ambient occlusion (screen)", "Darkens corners and contact areas from the depth guide alone (ray tracing or"
                + " raster depth): samples around each pixel's surface; radius in blocks, at most maxDarkening.", """
            float t = mosaicDepth(uv);
            if (t >= 1.0e5) return color;
            float3 p = mosaicHitPos(uv), n = mosaicNormal(uv);
            // interleaved gradient noise, shifted every frame: an even pattern Temporal smoothing resolves cleanly
            float2 px = uv * frame.viewSize.xy + float2(5.588238, 5.588238) * glslMod(frame.timing.z, 64.0);
            float n0 = frac(52.9829189 * frac(dot(px, float2(0.06711056, 0.00583715)))) * 6.2831853;
            float occ = 0.0, count = 0.0;
            int k = int(clamp(samples, 1.0, 32.0));
            for (int i = 0; i < 32; i++) {
                if (i >= k) break;
                float a = n0 + float(i) * 2.3999632, r = (float(i) + 0.5) / float(k);
                float2 o = float2(cos(a), sin(a)) * r * radius / max(t, 0.5);
                float2 su = uv + o * float2(frame.viewSize.y / frame.viewSize.x, 1.0) * spread;
                if (su.x < 0.0 || su.y < 0.0 || su.x > 1.0 || su.y > 1.0) continue;
                float3 d = mosaicHitPos(su) - p;
                float l = length(d);
                if (l < 1e-3) continue;
                occ += max(dot(n, d / l) - angleBias, 0.0) * clamp(1.0 - l / (radius * 2.0), 0.0, 1.0);
                count += 1.0;
            }
            float ao = 1.0 - clamp(occ / max(count, 1.0) * 2.0 * strength, 0.0, maxDarkening);
            return float4(color.rgb * ao, color.a);""");
        add("Rendering", "float4 godRays(float4 color, float2 uv, float strength = 0.3, float decay = 0.96, float samples = 32, float3 shaftColor = float3(1.0, 0.86, 0.65), float edgeFalloff = 1.2, float sunHeightFade = 3)",
            "Light shafts (screen)", "Sun shafts streaming from the sun across the screen where the sky shows through"
                + " leaves and edges; fade toward the screen edge (edgeFalloff) and with a low sun (sunHeightFade).", """
            float3 L = mosaicSunDir();
            if (L.y <= 0.0) return color;
            float4 clip = mul(frame.projection, mul(frame.modelView, float4(L, 0.0)));
            if (clip.w <= 0.0) return color;
            float2 sun = clip.xy / clip.w * 0.5 + 0.5;
            int k = int(clamp(samples, 4.0, 64.0));
            float2 step = (sun - uv) / float(k);
            float2 q = uv;
            float w = 1.0, sum = 0.0;
            for (int i = 0; i < 64; i++) {
                if (i >= k) break;
                q += step;
                if (mosaicDepth(clamp(q, 0.0, 1.0)) >= 1.0e5) sum += w;
                w *= decay;
            }
            float edge = clamp(1.0 - length((sun - 0.5) * edgeFalloff), 0.0, 1.0);
            float3 light = shaftColor * sum / float(k) * strength * edge * clamp(L.y * sunHeightFade, 0.0, 1.0);
            return float4(color.rgb + light, color.a);""");
        add("Rendering", "float4 pathTraceGI(float4 color, float2 uv, float samples = 2, float bounces = 2, float strength = 1, float maxDistance = 32, float shadowDistance = 48, float3 sunColor = float3(1.0, 0.95, 0.85), float3 torchColor = float3(1.0, 0.7, 0.4), float glowStrength = 2, float skyStrength = 1)",
            "Path-traced GI", "Bounces light through the world volume (voxel paths with sun, sky and torches) and relights"
                + " the image with it: open ground stays, covered corners darken, bounced sun brightens and tints what is near."
                + " Noisy: more samples cost more (Temporal smoothing calms it).", """
            float t0 = mosaicDepth(uv);
            if (t0 >= 1.0e5) return color;
            float3 n0 = mosaicNormal(uv);
            float3 p0 = mosaicHitPos(uv) + n0 * 0.02;
            uint seed = uint(uv.x * frame.viewSize.x) * 1973u + uint(uv.y * frame.viewSize.y) * 9277u + uint(frame.timing.z) * 26699u;
            float3 L = mosaicSunDir(), irradiance = float3(0.0), skyIrr = float3(0.0);
            int ns = int(clamp(samples, 1.0, 16.0)), nb = int(clamp(bounces, 1.0, 4.0));
            for (int s = 0; s < ns; s++) {
                float3 pos = p0, nrm = n0, throughput = float3(1.0);
                for (int b = 0; b < nb; b++) {
                    seed = seed * 747796405u + 2891336453u;
                    float r1 = float((seed >> 8) & 0xFFFFFFu) / 16777216.0;
                    seed = seed * 747796405u + 2891336453u;
                    float r2 = float((seed >> 8) & 0xFFFFFFu) / 16777216.0;
                    float3 tg = normalize(abs(nrm.y) < 0.99 ? cross(nrm, float3(0.0, 1.0, 0.0)) : cross(nrm, float3(1.0, 0.0, 0.0)));
                    float3 bt = cross(nrm, tg);
                    float phi = 6.2831853 * r1, cr = sqrt(r2);
                    float3 dir = normalize(tg * cos(phi) * cr + bt * sin(phi) * cr + nrm * sqrt(1.0 - r2));
                    float3 hn, sn;
                    float hm, sm;
                    float tt = mosaicVoxelTrace(pos, dir, maxDistance, hn, hm);
                    if (tt < 0.0) { skyIrr += throughput * mosaicSky(dir) * skyStrength; break; }
                    float3 hp = pos + dir * tt;
                    float3 alb = mosaicAlbedo(hm);
                    float lamp = mosaicBlockLightAt(hp + hn * 0.5), sky = mosaicSkyLightAt(hp + hn * 0.5);
                    float ndl = max(dot(hn, L), 0.0);
                    float vis = ndl > 0.0 && mosaicVoxelTrace(hp + hn * 0.01, L, shadowDistance, sn, sm) < 0.0 ? 1.0 : 0.0;
                    float3 emit = (hm == 2.0 || hm == 13.0) ? alb * glowStrength : float3(0.0);
                    irradiance += throughput * alb * (sunColor * ndl * vis * sky + torchColor * lamp * lamp) + throughput * emit;
                    throughput *= alb;
                    pos = hp + hn * 0.01;
                    nrm = hn;
                }
            }
            irradiance /= float(ns);
            skyIrr /= float(ns);
            // the image already holds the game's (white) sky light: relight it against what an open surface gets from the sky, so
            // open ground stays as it is, covered corners darken and bounced sun brightens (and tints) what is near it
            float3 open = max(0.5 * (mosaicSky(float3(0.0, 1.0, 0.0)) + mosaicSky(normalize(float3(1.0, 0.25, 0.0)))) * skyStrength, float3(0.02));
            float3 gi = skyIrr / open + irradiance / max(dot(open, float3(0.2126, 0.7152, 0.0722)), 0.05);
            return float4(color.rgb * lerp(float3(1.0), gi, strength), color.a);""");
        add("Rendering", "float4 rtAmbientOcclusion(float4 color, float2 uv, float radius = 1.5, float samples = 4, float strength = 0.8, float bias = 0.02)",
            "RT ambient occlusion", "Hardware rays around each surface darken corners and crevices: radius in blocks.", """
            if (mosaicDepth(uv) >= 1.0e5) return color;
            float3 n = mosaicNormal(uv), p = mosaicHitPos(uv) + n * bias;
            float3 tg = normalize(abs(n.y) < 0.99 ? cross(n, float3(0.0, 1.0, 0.0)) : cross(n, float3(1.0, 0.0, 0.0)));
            float3 bt = cross(n, tg);
            int ns = int(clamp(samples, 1.0, 16.0));
            float occluded = 0.0, angle = frac(sin(dot(uv * frame.viewSize.xy, float2(12.9898, 78.233))) * 43758.5453) * 6.2831853;
            for (int i = 0; i < ns; i++) {
                float a = angle + float(i) * 2.399963, r = sqrt((float(i) + 0.5) / float(ns));
                float3 dir = normalize(tg * cos(a) * r + bt * sin(a) * r + n * sqrt(1.0 - r * r));
                if (mosaicTrace(p, dir, radius) >= 0.0) occluded += 1.0;
            }
            return float4(color.rgb * (1.0 - strength * occluded / float(ns)), color.a);""");
        add("Rendering", "float4 rtReflections(float4 color, float2 uv, float amount = 0.35, float material = 1, float maxDistance = 128, float f0 = 0.02, float bias = 0.02, float offscreen = 0.5)", "RT reflections",
            "Hardware-traced mirror reflections on one material class (1 water by default; -1 = every surface); offscreen = how dark a"
                + " reflection of something outside the screen is.", """
            float m = mosaicHitMaterial(uv);
            if (mosaicDepth(uv) >= 1.0e5 || (material >= 0.0 && m != floor(material + 0.5))) return color;
            float3 n = mosaicNormal(uv), v = mosaicViewDir(uv);
            float3 r = reflect(v, n), p = mosaicHitPos(uv) + n * bias;
            float t = mosaicTrace(p, r, maxDistance);
            float3 refl = mosaicSky(r);
            if (t >= 0.0) {
                float4 clip = mul(frame.projection, mul(frame.modelView, float4(p + r * t, 1.0)));
                float2 suv = clip.xy / clip.w * 0.5 + 0.5;
                refl = (clip.w > 0.0 && all(suv >= 0.0) && all(suv <= 1.0)) ? mosaicScene(suv).rgb : color.rgb * offscreen;
            }
            float fres = f0 + (1.0 - f0) * pow(1.0 - max(dot(-v, n), 0.0), 5.0);
            return float4(lerp(color.rgb, refl, clamp(amount + fres, 0.0, 1.0) * amount * 2.0), color.a);""");
        // shading building blocks
        add("Shading", "float fresnelSchlick(float cosTheta, float f0 = 0.04, float power = 5)", "Fresnel (Schlick)",
            "How reflective a surface is at a view angle (cosTheta = dot(normal, toViewer)).", """
            return f0 + (1.0 - f0) * pow(1.0 - clamp(cosTheta, 0.0, 1.0), power);""");
        add("Shading", "float ggxSpecular(float3 n, float3 v, float3 l, float roughness = 0.5)", "GGX specular",
            "Microfacet highlight strength (n normal, v to viewer, l to light).", """
            float3 h = normalize(v + l);
            float a = max(roughness * roughness, 1e-3), a2 = a * a;
            float nh = max(dot(n, h), 0.0), nv = max(dot(n, v), 1e-4), nl = max(dot(n, l), 0.0);
            float d = a2 / (3.14159265 * pow(nh * nh * (a2 - 1.0) + 1.0, 2.0));
            float k = a * 0.5;
            float g = nv / (nv * (1.0 - k) + k) * nl / (nl * (1.0 - k) + k);
            return d * g / (4.0 * nv + 1e-4);""");
        add("Shading", "float lambert(float3 n, float3 l, float wrap = 0)", "Lambert diffuse",
            "Diffuse light: dot(normal, toLight), never negative; wrap > 0 lets light reach past the terminator (foliage, cloth).", """
            return max((dot(normalize(n), normalize(l)) + wrap) / (1.0 + wrap), 0.0);""");
        add("Shading", "float3 acesTonemap(float3 c, float exposure = 0)", "ACES tonemap", "Filmic curve from HDR to display range (exposure in stops).", """
            c *= exp2(exposure);
            return clamp((c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14), 0.0, 1.0);""");
        add("Shading", "float3 skyColor(float3 dir)", "Sky color", "The analytic sky in a direction (follows the time of day).", """
            return mosaicSky(normalize(dir));""");
        add("Shading", "float3 materialColor(float material)", "Material color", "Typical colour of a material class.", """
            return mosaicAlbedo(material);""");
        add("Shading", "float sunVisibility(float2 uv, float maxDistance = 64, float farShadowFrom = 40, float farShadowTo = 192, float bias = 0.03, float biasPerBlock = 0.004, float selfHit = 0.35, float sunAngularRadius = 0.02)",
            "Sun visibility (voxels)", "1 where the sun (the moon at night) reaches the pixel's surface, 0 in shadow: a ray through the world"
                + " volume up to maxDistance, then the height field from farShadowFrom to farShadowTo; works without hardware ray tracing.", """
            float t = mosaicDepth(uv);
            if (t >= 1.0e5) return 1.0;
            float3 n = mosaicNormal(uv), n2;
            float m2;
            float3 L = mosaicSunDir();
            if (L.y < 0.0) L = -L;
            if (dot(n, L) <= 0.0) return 0.0;
            if (sunAngularRadius > 0.0) { // soft shadows: a point of the sun's disc, a new one every frame (TAA / Accumulate average them)
                float3 jh = mosaicHash33(float3(uv * frame.viewSize.xy, 0.0) + float3(frame.timing.z * 0.6180339, frame.timing.z * 0.4142135, 0.0));
                float3 jt = normalize(abs(L.y) < 0.99 ? cross(L, float3(0.0, 1.0, 0.0)) : cross(L, float3(1.0, 0.0, 0.0)));
                float3 jb = cross(L, jt);
                float ja = jh.y * 6.2831853, jr = sqrt(jh.x) * sunAngularRadius;
                L = normalize(L + (jt * cos(ja) + jb * sin(ja)) * jr);
            }
            // positions rebuilt from depth drift with distance: the start moves off the surface by more far away, and a
            // hit right at the start is the pixel's own block, not a caster
            float3 p = mosaicEye() + mosaicViewDir(uv) * t + n * (bias + t * biasPerBlock);
            float h = mosaicVoxelTrace(p, L, maxDistance, n2, m2);
            if (h >= selfHit) return 0.0;
            return mosaicFarShadow(p, L, t > farShadowFrom ? 1.5 : farShadowFrom, farShadowTo);""");
        add("Shading", "float voxelDistance(float3 origin, float3 dir, float maxDistance = 96)", "Voxel distance",
            "Distance along a ray to the first solid block of the world volume (-1 = none).", """
            float3 n;
            float m;
            return mosaicVoxelTrace(origin, normalize(dir), maxDistance, n, m);""");
    }

    // ---------------------------------------------------------------- render pipeline: the pieces of a renderer of your own
    // Each takes surface data (position, normal, light levels from the G-buffer nodes) and gives light in linear HDR, so a
    // renderer is wired as: G-buffer -> lights (+ GI into a Buffer, Accumulate, Denoise) -> Combine -> Tone map -> TAA.
    // Every number that changes the picture is a parameter: nothing is decided inside a node.
    static {
        add("Render pipeline", "float3 sceneAlbedo(float2 uv, float brightness = 1, float gamma = 2.2, float lightCurve = 1.4, float minLight = 0.05, float ambientFloor = 0.08, float nightLevel = 0.2)",
            "Albedo (from the game image)", "The surface colour without the game's own lighting, in linear light: the game image (gamma)"
                + " divided by an estimate of its light map (sky light by time of day, block light; lightCurve, the darkest light"
                + " minLight, a floor ambientFloor, night sky level nightLevel). The base colour of a renderer of your own.", """
            float3 c = pow(max(mosaicScene(uv).rgb, float3(0.0)), float3(gamma));
            if (mosaicDepth(uv) >= 1.0e5) return c;
            float sky = mosaicHitSkyLight(uv), lamp = mosaicHitBlockLight(uv);
            float day = clamp(mosaicSunDir().y * 4.0 + 0.35, nightLevel, 1.0);
            float lm = max(max(sky * day, lamp), minLight);
            lm = pow(lm, lightCurve) * (1.0 - ambientFloor) + ambientFloor;
            return clamp(c / lm, float3(0.0), float3(1.0)) * brightness;""");
        add("Render pipeline", "float3 sunLight(float3 position, float3 normal, float shadows = 1, float intensity = 2.2, float3 sunColor = float3(1.0, 0.95, 0.88), float3 sunsetColor = float3(1.0, 0.45, 0.18), float sunsetHeight = 0.35, float3 moonColor = float3(0.32, 0.4, 0.62), float moonLevel = 0.06, float horizonFade = 0.08, float shadowDistance = 64, float farShadowFrom = 40, float farShadowTo = 192, float bias = 0.03, float biasPerBlock = 0.004, float selfHit = 0.35, float visibility = -1, float sunAngularRadius = 0.02)",
            "Sun & moon light", "Direct light of the sun (the moon at night) on a surface: colours by day, at sunset (below sunsetHeight)"
                + " and at night (moonColor x moonLevel), fading at the horizon; shadows through the world volume up to shadowDistance,"
                + " then the height field from farShadowFrom to farShadowTo blocks; bias, biasPerBlock and selfHit keep surfaces from"
                + " shadowing themselves; wire a Sun shadow node into visibility (0..1) to share one shadow ray with Sun specular."
                + " position and normal from the G-buffer nodes.", """
            float3 L = mosaicSunDir();
            float moon = L.y < 0.0 ? 1.0 : 0.0;
            if (L.y < 0.0) L = -L;
            float ndl = max(dot(normal, L), 0.0);
            if (ndl <= 0.0 || length(position) > 4000.0) return float3(0.0);
            float vis = visibility >= 0.0 ? visibility : 1.0;
            if (visibility < 0.0 && shadows > 0.5) {
                float3 n2;
                float m2;
                float d = length(position);
                float3 p = position + normal * (bias + d * biasPerBlock);
                float3 L0 = L;
            if (sunAngularRadius > 0.0) { // soft shadows: a point of the sun's disc, a new one every frame (TAA / Accumulate average them)
                float3 jh = mosaicHash33(position * 7.13 + float3(frame.timing.z * 0.6180339, frame.timing.z * 0.4142135, 0.0));
                float3 jt = normalize(abs(L.y) < 0.99 ? cross(L, float3(0.0, 1.0, 0.0)) : cross(L, float3(1.0, 0.0, 0.0)));
                float3 jb = cross(L, jt);
                float ja = jh.y * 6.2831853, jr = sqrt(jh.x) * sunAngularRadius;
                L = normalize(L + (jt * cos(ja) + jb * sin(ja)) * jr);
            }
                float h = mosaicVoxelTrace(p, L, shadowDistance, n2, m2);
                vis = h >= selfHit ? 0.0 : mosaicFarShadow(p, L, d > farShadowFrom ? 1.5 : farShadowFrom, farShadowTo);
                L = L0;
            }
            float3 col = lerp(sunsetColor, sunColor, smoothstep(0.0, sunsetHeight, L.y));
            col = lerp(col, moonColor * moonLevel, moon);
            return col * ndl * vis * intensity * smoothstep(0.0, horizonFade, L.y);""");
        add("Render pipeline", "float sunShadow(float3 position, float3 normal, float shadowDistance = 64, float farShadowFrom = 40, float farShadowTo = 192, float bias = 0.03, float biasPerBlock = 0.004, float selfHit = 0.35, float sunAngularRadius = 0.02)",
            "Sun shadow", "1 where the sun (the moon at night) reaches a surface, 0 in shadow: through the world volume up to shadowDistance,"
                + " then the height field from farShadowFrom to farShadowTo. Wire it into Sun & moon light and Sun specular (visibility)"
                + " so both use one shadow ray. sunAngularRadius (radians) softens the shadow edges like a real sun disc.", """
            float3 L = mosaicSunDir();
            if (L.y < 0.0) L = -L;
            if (sunAngularRadius > 0.0) { // soft shadows: a point of the sun's disc, a new one every frame (TAA / Accumulate average them)
                float3 jh = mosaicHash33(position * 7.13 + float3(frame.timing.z * 0.6180339, frame.timing.z * 0.4142135, 0.0));
                float3 jt = normalize(abs(L.y) < 0.99 ? cross(L, float3(0.0, 1.0, 0.0)) : cross(L, float3(1.0, 0.0, 0.0)));
                float3 jb = cross(L, jt);
                float ja = jh.y * 6.2831853, jr = sqrt(jh.x) * sunAngularRadius;
                L = normalize(L + (jt * cos(ja) + jb * sin(ja)) * jr);
            }
            if (dot(normal, L) <= 0.0 || length(position) > 4000.0) return 0.0;
            float3 n2;
            float m2;
            float d = length(position);
            float3 p = position + normal * (bias + d * biasPerBlock);
            float h = mosaicVoxelTrace(p, L, shadowDistance, n2, m2);
            return h >= selfHit ? 0.0 : mosaicFarShadow(p, L, d > farShadowFrom ? 1.5 : farShadowFrom, farShadowTo);""");
        add("Render pipeline", "float materialRoughness(float2 uv, float defaultRoughness = 0.75, float water = 0.04, float ice = 0.12, float glass = 0.05, float metal = 0.35, float snow = 0.6, float leaves = 0.55, float stone = 0.8)",
            "Roughness (by material)", "Surface roughness of what the pixel shows, per material class (0 mirror .. 1 matte): feeds Sun specular and reflections.", """
            float m = mosaicHitMaterial(uv);
            if (m == 1.0) return water;
            if (m == 10.0) return ice;
            if (m == 11.0) return glass;
            if (m == 12.0) return metal;
            if (m == 9.0) return snow;
            if (m == 5.0) return leaves;
            if (m == 3.0) return stone;
            return defaultRoughness;""");
        add("Render pipeline", "float3 sunSpecular(float3 position, float3 normal, float roughness = 0.5, float visibility = 1, float f0 = 0.04, float intensity = 2.2, float3 sunColor = float3(1.0, 0.95, 0.88), float3 sunsetColor = float3(1.0, 0.45, 0.18), float sunsetHeight = 0.35, float horizonFade = 0.08, float maxHighlight = 16)",
            "Sun specular", "The sun's highlight on a surface (GGX microfacets with Schlick Fresnel): sharp on water and glass, broad on stone;"
                + " roughness from Roughness (by material), visibility from Sun shadow. Added to the light after the albedo (it is not tinted by it).", """
            float3 L = mosaicSunDir();
            if (L.y <= 0.0 || length(position) > 4000.0) return float3(0.0);
            float3 v = normalize(mosaicEye() - position);
            float3 h = normalize(v + L);
            float a = max(roughness * roughness, 1e-3), a2 = a * a;
            float nh = max(dot(normal, h), 0.0), nv = max(dot(normal, v), 1e-4), nl = max(dot(normal, L), 0.0);
            if (nl <= 0.0) return float3(0.0);
            float dd = nh * nh * (a2 - 1.0) + 1.0;
            float D = a2 / (3.14159265 * dd * dd);
            float k = a * 0.5;
            float G = nv / (nv * (1.0 - k) + k) * nl / (nl * (1.0 - k) + k);
            float F = f0 + (1.0 - f0) * pow(1.0 - max(dot(h, v), 0.0), 5.0);
            float spec = min(D * G * F / (4.0 * nv * nl + 1e-4) * nl, maxHighlight);
            float3 col = lerp(sunsetColor, sunColor, smoothstep(0.0, sunsetHeight, L.y));
            return col * spec * visibility * intensity * smoothstep(0.0, horizonFade, L.y);""");
        add("Render pipeline", "float4 atmosphere(float4 color, float2 uv, float density = 0.006, float start = 16, float heightFalloff = 0.03, float seaLevel = 63, float3 tint = float3(1.0), float sunScatter = 0.8, float scatterSharpness = 8, float skyAmount = 0, float maxFog = 1)",
            "Atmosphere", "Aerial perspective in linear light: distant blocks fade into the colour of the sky toward them, thicker near sea level"
                + " (heightFalloff per block above seaLevel) and glowing toward the sun (sunScatter, scatterSharpness). Put it before Tone map.", """
            float t = mosaicDepth(uv);
            float3 d = mosaicViewDir(uv);
            if (t >= 1.0e5 && skyAmount <= 0.0) return color;
            float dist = t >= 1.0e5 ? 1000.0 : max(t - start, 0.0);
            float h = mosaicEye().y + frame.cameraPosition.y + d.y * min(t, 1000.0) * 0.5 - seaLevel;
            float thick = exp(-max(h, 0.0) * heightFalloff);
            float f = clamp((1.0 - exp(-dist * density * thick)) * (t >= 1.0e5 ? skyAmount : 1.0), 0.0, maxFog);
            float3 L = mosaicSunDir();
            float3 haze = mosaicSky(normalize(float3(d.x, max(d.y, 0.02), d.z))) * tint
                + float3(1.0, 0.85, 0.6) * pow(max(dot(d, L), 0.0), scatterSharpness) * sunScatter * clamp(L.y * 4.0, 0.0, 1.0);
            return float4(lerp(color.rgb, haze, f), color.a);""");
        add("Render pipeline", "float3 proceduralSky(float3 dir, float3 zenithColor = float3(0.22, 0.42, 0.85), float3 horizonColor = float3(0.68, 0.80, 0.96), float gradientPower = 0.6, float3 sunsetColor = float3(1.0, 0.45, 0.2), float sunsetHeight = 0.3, float sunsetGlow = 0.9, float sunsetBelow = 0.25, float sunsetSpread = 2.5, float3 nightColor = float3(0.01, 0.015, 0.04), float dayRise = 2.5, float dayOffset = 0.3, float groundDarkening = 0.4, float3 sunColor = float3(1.0, 0.92, 0.8), float sunSize = 0.0004, float sunBrightness = 20, float sunGlow = 0.6, float sunGlowSharpness = 32, float3 moonColor = float3(0.8, 0.85, 1.0), float moonSize = 0.0003, float starDensity = 0.002, float starScale = 400, float starBrightness = 0.8, float cloudCoverage = 0.5, float cloudHeight = 192, float cloudScale = 0.008, float cloudSoftness = 0.18, float cloudDetail = 4, float cloudOpacity = 0.9, float3 cloudColor = float3(1.0), float3 cloudShadowColor = float3(0.45, 0.5, 0.6), float cloudSelfShadow = 0.35, float nightCloudLevel = 0.05, float2 windDirection = float2(1.0, 0.3), float windSpeed = 0.01, float cloudChange = 0.02, float cloudFadeDistance = 6000)",
            "Sky (procedural)", "A sky of your own in linear HDR for any direction: day gradient (zenith, horizon), sunset glow toward the sun,"
                + " night, sun and moon discs, stars, and a cloud layer drifting with the wind (coverage, height, scale, softness, colours)."
                + " Use it for reflections and GI misses; Sky background draws it behind the world.", """

            float3 L = mosaicSunDir();
            float sunUp = L.y;
            float day = clamp(sunUp * dayRise + dayOffset, 0.0, 1.0);
            float sunset = smoothstep(-sunsetBelow, 0.0, sunUp) * (1.0 - smoothstep(0.0, sunsetHeight, sunUp));
            float up = clamp(dir.y, 0.0, 1.0);
            float3 dayCol = lerp(horizonColor, zenithColor, pow(up, gradientPower));
            float towardSun = pow(max(dot(normalize(float3(dir.x, 0.0, dir.z) + 1e-4), normalize(float3(L.x, 0.0, L.z) + 1e-4)), 0.0), 2.0);
            float3 c = dayCol * day + nightColor * (1.0 - day);
            // sunset glow: low in the sky, strongest toward the sun, lasting while the sun is just below the horizon
            c += sunsetColor * sunsetGlow * sunset * (0.25 + 0.75 * towardSun) * pow(1.0 - up, sunsetSpread);
            c *= lerp(1.0, groundDarkening, clamp(-dir.y * 4.0, 0.0, 1.0));
            // sun and moon discs
            float sd = dot(dir, L), md = dot(dir, -L);
            c += sunColor * (smoothstep(1.0 - sunSize, 1.0 - sunSize * 0.7, sd) * sunBrightness + pow(max(sd, 0.0), sunGlowSharpness) * sunGlow) * step(0.0, sunUp + 0.05);
            c += moonColor * smoothstep(1.0 - moonSize, 1.0 - moonSize * 0.7, md) * (1.0 - day);
            // stars: a fixed pattern of the sky, at night
            float3 sp = floor(dir * starScale);
            float star = step(1.0 - starDensity, frac(sin(dot(sp, float3(12.9898, 78.233, 37.719))) * 43758.5453));
            c += float3(star) * starBrightness * (1.0 - day) * step(0.0, dir.y);
            // clouds: a noise layer on a plane cloudHeight above the world, drifting with the wind
            if (cloudCoverage > 0.0 && dir.y > 0.01) {
                float camY = mosaicEye().y + frame.cameraPosition.y;
                float tc = (cloudHeight - camY) / dir.y;
                if (tc > 0.0) {
                    float2 wp = (frame.cameraPosition.xz + mosaicEye().xz + dir.xz * tc) * cloudScale + windDirection * frame.timing.x * windSpeed;
                    float n = mosaicNoise(float3(wp, frame.timing.x * cloudChange), cloudDetail, 0.55, 0.0);
                    float dens = smoothstep(1.0 - cloudCoverage, 1.0 - cloudCoverage + cloudSoftness, n);
                    dens *= clamp(1.0 - tc / cloudFadeDistance, 0.0, 1.0);
                    float3 sunTint = lerp(sunsetColor, float3(1.0), smoothstep(0.0, sunsetHeight, sunUp));
                    float3 cloud = lerp(cloudShadowColor, cloudColor * sunTint, clamp(day + 0.1, 0.0, 1.0) * (1.0 - n * cloudSelfShadow))
                        * max(day, nightCloudLevel);
                    c = lerp(c, cloud, dens * cloudOpacity);
                }
            }
            return c;""");
        add("Render pipeline", "float4 skyBackground(float4 color, float2 uv, float3 zenithColor = float3(0.22, 0.42, 0.85), float3 horizonColor = float3(0.68, 0.80, 0.96), float gradientPower = 0.6, float3 sunsetColor = float3(1.0, 0.45, 0.2), float sunsetHeight = 0.3, float sunsetGlow = 0.9, float sunsetBelow = 0.25, float sunsetSpread = 2.5, float3 nightColor = float3(0.01, 0.015, 0.04), float dayRise = 2.5, float dayOffset = 0.3, float groundDarkening = 0.4, float3 sunColor = float3(1.0, 0.92, 0.8), float sunSize = 0.0004, float sunBrightness = 20, float sunGlow = 0.6, float sunGlowSharpness = 32, float3 moonColor = float3(0.8, 0.85, 1.0), float moonSize = 0.0003, float starDensity = 0.002, float starScale = 400, float starBrightness = 0.8, float cloudCoverage = 0.5, float cloudHeight = 192, float cloudScale = 0.008, float cloudSoftness = 0.18, float cloudDetail = 4, float cloudOpacity = 0.9, float3 cloudColor = float3(1.0), float3 cloudShadowColor = float3(0.45, 0.5, 0.6), float cloudSelfShadow = 0.35, float nightCloudLevel = 0.05, float2 windDirection = float2(1.0, 0.3), float windSpeed = 0.01, float cloudChange = 0.02, float cloudFadeDistance = 6000)",
            "Sky background", "Replaces the pixels that see the sky with the procedural sky (the same inputs as Sky (procedural));"
                + " world pixels pass through. Put it after Combine, before Atmosphere and Tone map.", """
            if (mosaicDepth(uv) < 1.0e5) return color;
            float3 dir = mosaicViewDir(uv);

            float3 L = mosaicSunDir();
            float sunUp = L.y;
            float day = clamp(sunUp * dayRise + dayOffset, 0.0, 1.0);
            float sunset = smoothstep(-sunsetBelow, 0.0, sunUp) * (1.0 - smoothstep(0.0, sunsetHeight, sunUp));
            float up = clamp(dir.y, 0.0, 1.0);
            float3 dayCol = lerp(horizonColor, zenithColor, pow(up, gradientPower));
            float towardSun = pow(max(dot(normalize(float3(dir.x, 0.0, dir.z) + 1e-4), normalize(float3(L.x, 0.0, L.z) + 1e-4)), 0.0), 2.0);
            float3 c = dayCol * day + nightColor * (1.0 - day);
            // sunset glow: low in the sky, strongest toward the sun, lasting while the sun is just below the horizon
            c += sunsetColor * sunsetGlow * sunset * (0.25 + 0.75 * towardSun) * pow(1.0 - up, sunsetSpread);
            c *= lerp(1.0, groundDarkening, clamp(-dir.y * 4.0, 0.0, 1.0));
            // sun and moon discs
            float sd = dot(dir, L), md = dot(dir, -L);
            c += sunColor * (smoothstep(1.0 - sunSize, 1.0 - sunSize * 0.7, sd) * sunBrightness + pow(max(sd, 0.0), sunGlowSharpness) * sunGlow) * step(0.0, sunUp + 0.05);
            c += moonColor * smoothstep(1.0 - moonSize, 1.0 - moonSize * 0.7, md) * (1.0 - day);
            // stars: a fixed pattern of the sky, at night
            float3 sp = floor(dir * starScale);
            float star = step(1.0 - starDensity, frac(sin(dot(sp, float3(12.9898, 78.233, 37.719))) * 43758.5453));
            c += float3(star) * starBrightness * (1.0 - day) * step(0.0, dir.y);
            // clouds: a noise layer on a plane cloudHeight above the world, drifting with the wind
            if (cloudCoverage > 0.0 && dir.y > 0.01) {
                float camY = mosaicEye().y + frame.cameraPosition.y;
                float tc = (cloudHeight - camY) / dir.y;
                if (tc > 0.0) {
                    float2 wp = (frame.cameraPosition.xz + mosaicEye().xz + dir.xz * tc) * cloudScale + windDirection * frame.timing.x * windSpeed;
                    float n = mosaicNoise(float3(wp, frame.timing.x * cloudChange), cloudDetail, 0.55, 0.0);
                    float dens = smoothstep(1.0 - cloudCoverage, 1.0 - cloudCoverage + cloudSoftness, n);
                    dens *= clamp(1.0 - tc / cloudFadeDistance, 0.0, 1.0);
                    float3 sunTint = lerp(sunsetColor, float3(1.0), smoothstep(0.0, sunsetHeight, sunUp));
                    float3 cloud = lerp(cloudShadowColor, cloudColor * sunTint, clamp(day + 0.1, 0.0, 1.0) * (1.0 - n * cloudSelfShadow))
                        * max(day, nightCloudLevel);
                    c = lerp(c, cloud, dens * cloudOpacity);
                }
            }
            return float4(c, color.a);""");
        add("Render pipeline", "float3 torchLightShadowed(float3 position, float3 normal, float blockLight, float3 tint = float3(1.0, 0.6, 0.3), float intensity = 2, float falloff = 2.5, float shadowStrength = 0.85, float wrap = 0.35, float probe = 0.6, float bias = 0.05, float blocksPerLevel = 15)",
            "Block light (directional, shadowed)", "Torch, lamp and lava light with a direction and shadows: the light comes from where the"
                + " block light level rises (its gradient in the world volume), is shaded by the angle to the surface (wrap softens it)"
                + " and a ray toward the source darkens it by shadowStrength when a block is in between.", """
            float b = clamp(blockLight, 0.0, 1.0);
            if (b <= 0.0) return float3(0.0);
            float3 p = position + normal * probe;
            float3 g = float3(mosaicBlockLightAt(p + float3(1.0, 0.0, 0.0)) - mosaicBlockLightAt(p - float3(1.0, 0.0, 0.0)),
                mosaicBlockLightAt(p + float3(0.0, 1.0, 0.0)) - mosaicBlockLightAt(p - float3(0.0, 1.0, 0.0)),
                mosaicBlockLightAt(p + float3(0.0, 0.0, 1.0)) - mosaicBlockLightAt(p - float3(0.0, 0.0, 1.0)));
            float level = pow(b, falloff) * intensity;
            if (length(g) < 1e-4) return tint * level;
            float3 ld = normalize(g);
            float dist = max((1.0 - b) * blocksPerLevel, 0.5);
            float3 n2;
            float m2;
            float h = mosaicVoxelTrace(position + normal * bias, ld, max(dist - 0.5, 0.1), n2, m2);
            float vis = h >= 0.0 ? 1.0 - shadowStrength : 1.0;
            float ndl = max((dot(normal, ld) + wrap) / (1.0 + wrap), 0.0);
            return tint * level * ndl * vis;""");
        add("Render pipeline", "float4 brightPass(float4 color, float threshold = 1.2, float knee = 0.6, float clampMax = 64)",
            "Bright pass", "What glows: the part of HDR light above threshold with a soft knee, capped at clampMax (no fireflies);"
                + " feed it into a Buffer at 1/2 for a bloom chain.", """
            float l = max(max(color.r, color.g), color.b);
            float soft = clamp(l - threshold + knee, 0.0, 2.0 * knee);
            soft = soft * soft / (4.0 * knee + 1e-4);
            float w = max(soft, l - threshold) / max(l, 1e-4);
            return float4(min(color.rgb * w, float3(clampMax)), 1.0);""");
        add("Render pipeline", "float4 bloomMix(float4 base, float4 a, float4 b, float4 c, float strength = 0.06, float weightA = 1, float weightB = 1, float weightC = 1, float3 tint = float3(1.0))",
            "Bloom mix", "Adds three bloom levels (1/2, 1/4, 1/8 buffers, blurred) to the HDR image, each with its weight, tinted.", """
            return float4(base.rgb + (a.rgb * weightA + b.rgb * weightB + c.rgb * weightC) * strength * tint, base.a);""");
        add("Render pipeline", "float4 logLuminance(float4 color, float floorLuminance = 0.0001)", "Log luminance",
            "log2 of the brightness of HDR light (in every channel): what Average (buffer) averages for auto exposure.", """
            float l = max(dot(color.rgb, float3(0.2126, 0.7152, 0.0722)), floorLuminance);
            return float4(float3(log2(l)), 1.0);""");
        add("Render pipeline", "float4 adaptExposure(float4 average, float4 previous, float speedUp = 3, float speedDown = 1.2)",
            "Adapt exposure", "Eye adaptation: moves last frame's average log brightness (previous, from Buffer last frame) toward this"
                + " frame's (average) - faster when it gets brighter (speedUp) than darker (speedDown), per second. Store it in a tiny Buffer.", """
            if (previous.a < 0.5) return float4(average.x, average.x, average.x, 1.0);
            float speed = average.x > previous.x ? speedUp : speedDown;
            float k = 1.0 - exp(-max(frame.timing.y, 0.0) * speed);
            float v = lerp(previous.x, average.x, clamp(k, 0.0, 1.0));
            return float4(v, v, v, 1.0);""");
        add("Render pipeline", "float4 autoExposure(float4 color, float4 adapted, float key = 0.18, float minEV = -4, float maxEV = 6, float compensation = 0)",
            "Auto exposure", "Scales HDR light so the adapted average brightness lands on key (middle grey), within minEV..maxEV stops,"
                + " plus compensation stops. Put it before Tone map.", """
            float ev = clamp(log2(key) - adapted.x, minEV, maxEV) + compensation;
            return float4(color.rgb * exp2(ev), color.a);""");
        add("Render pipeline", "float4 volumetricClouds(float4 color, float2 uv, float bottom = 170, float top = 240, float coverage = 0.5, float density = 0.035, float scale = 0.006, float detail = 3, float steps = 14, float lightSteps = 3, float absorption = 1.2, float3 sunColor = float3(1.0, 0.95, 0.88), float sunStrength = 3, float3 ambientColor = float3(0.55, 0.65, 0.8), float ambientStrength = 0.6, float forwardScatter = 0.6, float powder = 0.5, float2 windDirection = float2(1.0, 0.3), float windSpeed = 2, float fadeDistance = 9000, float nightLevel = 0.04)",
            "Clouds (volumetric)", "Ray-marched clouds in a slab between bottom and top (blocks above sea level 0): noise density with"
                + " coverage, light marched toward the sun (Beer and powder), forward scattering toward the sun, sky ambient, drifting"
                + " with the wind. Drawn over sky pixels; steps and lightSteps trade quality for speed.", """
            if (mosaicDepth(uv) < 1.0e5) return color;
            float3 d = mosaicViewDir(uv);
            if (d.y <= 0.01) return color;
            float3 cam = frame.cameraPosition.xyz + mosaicEye();
            float t0 = (bottom - cam.y) / d.y, t1 = (top - cam.y) / d.y;
            if (t1 <= 0.0) return color;
            t0 = max(t0, 0.0);
            float3 L = mosaicSunDir();
            float day = clamp(L.y * 4.0 + 0.3, 0.0, 1.0);
            if (L.y < 0.0) L = -L;
            int n = int(clamp(steps, 4.0, 64.0)), nl = int(clamp(lightSteps, 1.0, 8.0));
            float dt = (t1 - t0) / float(n);
            float jitter = frac(52.9829189 * frac(dot(uv * frame.viewSize.xy, float2(0.06711056, 0.00583715))) + frame.timing.z * 0.618);
            float3 wind = float3(windDirection.x, 0.0, windDirection.y) * frame.timing.x * windSpeed;
            float cosT = dot(d, L);
            float phase = lerp(1.0, (1.0 - forwardScatter * forwardScatter) / pow(1.0 + forwardScatter * forwardScatter - 2.0 * forwardScatter * cosT, 1.5), 0.5);
            float3 light = float3(0.0);
            float trans = 1.0;
            for (int i = 0; i < 64; i++) {
                if (i >= n || trans < 0.02) break;
                float3 p = cam + d * (t0 + (float(i) + jitter) * dt);
                float h = clamp((p.y - bottom) / max(top - bottom, 1.0), 0.0, 1.0);
                float shape = 4.0 * h * (1.0 - h);
                float nse = mosaicNoise((p + wind) * scale, detail, 0.5, 0.0);
                float dens = max(nse - (1.0 - coverage), 0.0) * shape * density * 10.0;
                if (dens <= 0.0) continue;
                float lightDepth = 0.0;
                for (int j = 0; j < 8; j++) {
                    if (j >= nl) break;
                    float3 q = p + L * (float(j) + 0.5) * (top - bottom) / float(nl) * 0.5;
                    float hq = clamp((q.y - bottom) / max(top - bottom, 1.0), 0.0, 1.0);
                    lightDepth += max(mosaicNoise((q + wind) * scale, detail, 0.5, 0.0) - (1.0 - coverage), 0.0) * 4.0 * hq * (1.0 - hq);
                }
                float beer = exp(-lightDepth * density * 10.0 * absorption * (top - bottom) / float(nl) * 0.5);
                float pow_ = 1.0 - exp(-dens * dt * 2.0) * powder;
                float3 lit = sunColor * sunStrength * beer * pow_ * phase * day + ambientColor * ambientStrength * max(day, nightLevel);
                float a = 1.0 - exp(-dens * dt * absorption);
                light += trans * a * lit;
                trans *= 1.0 - a;
            }
            float fade = clamp(1.0 - t0 / fadeDistance, 0.0, 1.0);
            return float4(lerp(color.rgb, color.rgb * trans + light, fade), color.a);""");
        add("Render pipeline", "float4 voxelFog(float4 color, float2 uv, float density = 0.01, float heightFalloff = 0.045, float seaLevel = 63, float noiseAmount = 0.6, float noiseScale = 0.12, float maxDistance = 96, float steps = 24, float3 fogColor = float3(0.72, 0.8, 0.92), float3 sunColor = float3(1.0, 0.88, 0.7), float sunStrength = 1.4, float forwardScatter = 0.6, float sunShadows = 1, float shadowEvery = 3, float shadowDistance = 32, float skyStrength = 0.35, float3 blockLightColor = float3(1.0, 0.58, 0.25), float blockLightStrength = 1.6, float caveFog = 0.25, float windSpeed = 0.4)",
            "Voxel fog", "Fog that lives in the world's blocks: every step reads its voxel - fog only in air, thicker near sea level"
                + " (heightFalloff), patchy per block (noiseAmount), lit by the sun with shafts where blocks shade it (sunShadows:"
                + " a voxel ray every shadowEvery steps), by the sky the voxel sees and by torches and lava in their own colour (blockLight)."
                + " Caves keep caveFog of it. steps and maxDistance trade quality for speed; a Buffer at 1/2 makes it cheap.", """
            float tEnd = min(mosaicDepth(uv), maxDistance);
            float3 d = mosaicViewDir(uv), eye = mosaicEye();
            int n = int(clamp(steps, 4.0, 96.0));
            float dt = tEnd / float(n);
            float jitter = frac(52.9829189 * frac(dot(uv * frame.viewSize.xy, float2(0.06711056, 0.00583715))) + frame.timing.z * 0.618);
            float3 L = mosaicSunDir();
            float day = clamp(L.y * 4.0 + 0.3, 0.0, 1.0);
            float3 Ls = L.y < 0.0 ? -L : L; // the moon lights the fog at night, faintly
            float lightLevel = L.y < 0.0 ? 0.12 : 1.0;
            float g = clamp(forwardScatter, -0.95, 0.95);
            float phase = (1.0 - g * g) / pow(1.0 + g * g - 2.0 * g * dot(d, Ls), 1.5) * 0.25 + 0.25;
            float3 base = floor(frame.cameraPosition.xyz);
            float3 wind = float3(1.0, 0.0, 0.35) * frame.timing.x * windSpeed;
            float3 light = float3(0.0);
            float trans = 1.0;
            float shadowVis = 1.0;
            int every = int(clamp(shadowEvery, 1.0, 16.0));
            for (int i = 0; i < 96; i++) {
                if (i >= n || trans < 0.02) break;
                float3 rel = eye + d * ((float(i) + jitter) * dt);
                int3 cell = mosaicBlock(rel);
                uint c = mosaicCell(cell);
                uint m = c & 0xFFu;
                if (m >= 2u && m != 6u) continue; // inside a block: no fog there
                float sky = float((c >> 12) & 15u) / 15.0, blk = float((c >> 8) & 15u) / 15.0;
                float3 wc = base + float3(cell); // the voxel, in world blocks: density is the same in all of it
                float h = exp(-clamp(wc.y - seaLevel, -32.0, 256.0) * heightFalloff);
                if (density * h < 1e-4) continue; // high above the fog: nothing to add
                float nz = mosaicNoise((wc + floor(wind)) * noiseScale, 2.0, 0.5, 0.0);
                float dens = density * h * lerp(1.0, nz * 2.0, clamp(noiseAmount, 0.0, 1.0)) * lerp(caveFog, 1.0, sky);
                if (dens <= 0.0) continue;
                float vis = sky * sky;
                if (sunShadows > 0.5 && day > 0.0 && sky > 0.0) {
                    // a voxel ray toward the sun every few steps (shadowEvery); the steps between keep its answer
                    if (i % every == 0) {
                        float3 nn; float mm;
                        shadowVis = mosaicVoxelTrace(rel, Ls, shadowDistance, nn, mm) < 0.0 ? 1.0 : 0.0;
                    }
                    vis = shadowVis;
                } else if (sky <= 0.0) vis = 0.0;
                float3 ins = sunColor * sunStrength * phase * vis * day * lightLevel
                    + fogColor * skyStrength * sky * max(day, 0.06)
                    + blockLightColor * blockLightStrength * blk * blk;
                float a = 1.0 - exp(-dens * dt);
                light += trans * a * ins;
                trans *= 1.0 - a;
            }
            return float4(color.rgb * trans + light, color.a);""");
        add("Render pipeline", "float4 voxelClouds(float4 color, float2 uv, float bottom = 192, float layers = 3, float cellSize = 12, float cellHeight = 4, float coverage = 0.42, float noiseScale = 0.09, float detail = 2, float opacity = 0.9, float3 cloudColor = float3(1.0, 1.0, 1.0), float3 shadowColor = float3(0.56, 0.6, 0.7), float sunShading = 0.5, float faceShading = 1, float2 windDirection = float2(1.0, 0.0), float windSpeed = 0.6, float maxCells = 96, float fadeDistance = 2400, float nightLevel = 0.12)",
            "Voxel clouds", "Clouds built from boxes like the game's, but in 3D: a grid of cellSize x cellHeight x cellSize boxes,"
                + " layers deep above bottom; noise decides which boxes are cloud (coverage), the top face is lit, the sides"
                + " shaded like vanilla (faceShading) and boxes under other boxes darker (sunShading). opacity below 1 lets you"
                + " see through to the boxes behind. They drift with the wind and fade with distance.", """
            float3 d = mosaicViewDir(uv);
            float3 cam = frame.cameraPosition.xyz + mosaicEye();
            float top = bottom + max(layers, 1.0) * cellHeight;
            float tA, tB;
            if (abs(d.y) < 1e-4) { if (cam.y < bottom || cam.y > top) return color; tA = 0.0; tB = 1e5; }
            else {
                float t0 = (bottom - cam.y) / d.y, t1 = (top - cam.y) / d.y;
                tA = max(min(t0, t1), 0.0);
                tB = max(t0, t1);
            }
            float tScene = mosaicDepth(uv);
            if (tB <= tA || tA > tScene) return color;
            float2 drift = windDirection * frame.timing.x * windSpeed;
            float3 s = float3(cellSize, cellHeight, cellSize);
            float3 o = float3(cam.x - drift.x, cam.y - bottom, cam.z - drift.y) / s; // grid space: one unit per box
            float3 gd = d / s;
            float3 p = o + gd * (tA + 1e-3);
            int3 cell = int3(floor(p));
            int3 stp = int3(sign(gd));
            float3 delta = float3(abs(gd.x) > 1e-7 ? 1.0 / abs(gd.x) : 1e30, abs(gd.y) > 1e-7 ? 1.0 / abs(gd.y) : 1e30, abs(gd.z) > 1e-7 ? 1.0 / abs(gd.z) : 1e30);
            float3 f = p - float3(cell);
            float3 nextT = tA + float3(gd.x > 0.0 ? 1.0 - f.x : f.x, gd.y > 0.0 ? 1.0 - f.y : f.y, gd.z > 0.0 ? 1.0 - f.z : f.z) * delta;
            float3 L = mosaicSunDir();
            float day = max(clamp(L.y * 4.0 + 0.3, 0.0, 1.0), nightLevel);
            int nL = int(max(layers, 1.0));
            float t = tA;
            int axis = abs(d.y) * cellSize > abs(d.x) * cellHeight && abs(d.y) * cellSize > abs(d.z) * cellHeight ? 1 : (abs(d.x) > abs(d.z) ? 0 : 2);
            float3 acc = float3(0.0);
            float trans = 1.0;
            bool wasCloud = false; // boxes next to each other merge: only the outer faces are drawn
            int maxN = int(clamp(maxCells, 8.0, 256.0));
            for (int i = 0; i < 256; i++) {
                if (i >= maxN || trans < 0.03 || t > tScene || t > tB + 1e-3) break;
                bool isCloud = false;
                if (cell.y >= 0 && cell.y < nL) {
                    float ly = (float(cell.y) + 0.5) / float(nL);
                    float want = coverage * (1.0 - 0.35 * abs(ly - 0.5) * 2.0); // fuller in the middle layers
                    float nz = mosaicNoise(float3(cell) * float3(noiseScale, noiseScale * 2.0, noiseScale), detail, 0.5, 0.0);
                    isCloud = nz > 1.0 - want;
                    if (isCloud && !wasCloud) {
                        // vanilla-like faces: top bright, bottom dark, the sides in between
                        float face = axis == 1 ? (stp.y < 0 ? 1.0 : 0.7) : (axis == 0 ? 0.9 : 0.8);
                        face = lerp(1.0, face, faceShading);
                        int3 up = cell + int3(0, 1, 0);
                        float covered = 0.0;
                        if (up.y < nL) covered = mosaicNoise(float3(up) * float3(noiseScale, noiseScale * 2.0, noiseScale), detail, 0.5, 0.0) > 1.0 - want ? 1.0 : 0.0;
                        float3 col = lerp(shadowColor, cloudColor, face * (1.0 - sunShading * covered)) * day;
                        float fade = clamp(1.0 - t / fadeDistance, 0.0, 1.0);
                        float a = opacity * fade;
                        acc += trans * a * col;
                        trans *= 1.0 - a;
                    }
                }
                wasCloud = isCloud;
                if (nextT.x <= nextT.y && nextT.x <= nextT.z) { t = nextT.x; cell.x += stp.x; nextT.x += delta.x; axis = 0; }
                else if (nextT.y <= nextT.z) { t = nextT.y; cell.y += stp.y; nextT.y += delta.y; axis = 1; }
                else { t = nextT.z; cell.z += stp.z; nextT.z += delta.z; axis = 2; }
            }
            return float4(color.rgb * trans + acc, color.a);""");
        add("Render pipeline", "float4 waterBody(float4 color, float2 uv, float3 deepColor = float3(0.01, 0.06, 0.09), float3 absorption = float3(0.45, 0.12, 0.08), float refraction = 0.015, float clarity = 1, float gamma = 2.2, float maxDepth = 32)",
            "Water body", "What lies under a water surface, seen through it: the image refracted by the waves (refraction), colours absorbed"
                + " per block of water (absorption per channel, clarity), fading into deepColor. Linear light; put it before reflections.", """
            if (mosaicHitMaterial(uv) != 1.0 || mosaicUnderwater() > 0.5) return color;
            float d = min(mosaicWaterDepth(uv), maxDepth);
            float3 w = mosaicWorldPos(uv);
            float tm = frame.timing.x;
            float2 off = float2(sin(w.x * 1.9 + tm * 1.4) + sin(w.z * 2.7 - tm), cos(w.z * 2.1 + tm * 1.2) + cos(w.x * 3.1 + tm * 0.8)) * refraction;
            float3 under = pow(max(mosaicScene(clamp(uv + off, float2(0.0), float2(1.0))).rgb, float3(0.0)), float3(gamma));
            float3 keep = exp(-absorption * d / max(clarity, 0.01));
            return float4(lerp(deepColor, under, keep) * 0.5 + color.rgb * 0.5 * keep, color.a);""");
        add("Render pipeline", "float4 cloudLayer(float2 uv, float bottom = 170, float top = 240, float coverage = 0.5, float density = 0.035, float scale = 0.006, float detail = 3, float steps = 14, float lightSteps = 3, float absorption = 1.2, float3 sunColor = float3(1.0, 0.95, 0.88), float sunStrength = 3, float3 ambientColor = float3(0.55, 0.65, 0.8), float ambientStrength = 0.6, float forwardScatter = 0.6, float powder = 0.5, float2 windDirection = float2(1.0, 0.3), float windSpeed = 2, float fadeDistance = 9000, float nightLevel = 0.04)",
            "Cloud layer", "The volumetric clouds as a layer (light in rgb, transmittance in alpha) for a Buffer at 1/2 or 1/4: ray-marched clouds in a slab between bottom and top (blocks above sea level 0): noise density with"
                + " coverage, light marched toward the sun (Beer and powder), forward scattering toward the sun, sky ambient, drifting"
                + " with the wind. Composite it with Cloud composite; at 1/2 size it costs about a quarter.", """
            if (mosaicDepth(uv) < 1.0e5) return float4(0.0, 0.0, 0.0, 1.0);
            float3 d = mosaicViewDir(uv);
            if (d.y <= 0.01) return float4(0.0, 0.0, 0.0, 1.0);
            float3 cam = frame.cameraPosition.xyz + mosaicEye();
            float t0 = (bottom - cam.y) / d.y, t1 = (top - cam.y) / d.y;
            if (t1 <= 0.0) return float4(0.0, 0.0, 0.0, 1.0);
            t0 = max(t0, 0.0);
            float3 L = mosaicSunDir();
            float day = clamp(L.y * 4.0 + 0.3, 0.0, 1.0);
            if (L.y < 0.0) L = -L;
            int n = int(clamp(steps, 4.0, 64.0)), nl = int(clamp(lightSteps, 1.0, 8.0));
            float dt = (t1 - t0) / float(n);
            float jitter = frac(52.9829189 * frac(dot(uv * frame.viewSize.xy, float2(0.06711056, 0.00583715))) + frame.timing.z * 0.618);
            float3 wind = float3(windDirection.x, 0.0, windDirection.y) * frame.timing.x * windSpeed;
            float cosT = dot(d, L);
            float phase = lerp(1.0, (1.0 - forwardScatter * forwardScatter) / pow(1.0 + forwardScatter * forwardScatter - 2.0 * forwardScatter * cosT, 1.5), 0.5);
            float3 light = float3(0.0);
            float trans = 1.0;
            for (int i = 0; i < 64; i++) {
                if (i >= n || trans < 0.02) break;
                float3 p = cam + d * (t0 + (float(i) + jitter) * dt);
                float h = clamp((p.y - bottom) / max(top - bottom, 1.0), 0.0, 1.0);
                float shape = 4.0 * h * (1.0 - h);
                float nse = mosaicNoise((p + wind) * scale, detail, 0.5, 0.0);
                float dens = max(nse - (1.0 - coverage), 0.0) * shape * density * 10.0;
                if (dens <= 0.0) continue;
                float lightDepth = 0.0;
                for (int j = 0; j < 8; j++) {
                    if (j >= nl) break;
                    float3 q = p + L * (float(j) + 0.5) * (top - bottom) / float(nl) * 0.5;
                    float hq = clamp((q.y - bottom) / max(top - bottom, 1.0), 0.0, 1.0);
                    lightDepth += max(mosaicNoise((q + wind) * scale, detail, 0.5, 0.0) - (1.0 - coverage), 0.0) * 4.0 * hq * (1.0 - hq);
                }
                float beer = exp(-lightDepth * density * 10.0 * absorption * (top - bottom) / float(nl) * 0.5);
                float pow_ = 1.0 - exp(-dens * dt * 2.0) * powder;
                float3 lit = sunColor * sunStrength * beer * pow_ * phase * day + ambientColor * ambientStrength * max(day, nightLevel);
                float a = 1.0 - exp(-dens * dt * absorption);
                light += trans * a * lit;
                trans *= 1.0 - a;
            }
            float fade = clamp(1.0 - t0 / fadeDistance, 0.0, 1.0);
            return float4(light * fade, lerp(1.0, trans, fade));""");
        add("Render pipeline", "float4 waterBody(float4 color, float2 uv, float3 deepColor = float3(0.01, 0.06, 0.09), float3 absorption = float3(0.45, 0.12, 0.08), float refraction = 0.015, float clarity = 1, float gamma = 2.2, float maxDepth = 32)",
            "Water body", "What lies under a water surface, seen through it: the image refracted by the waves (refraction), colours absorbed"
                + " per block of water (absorption per channel, clarity), fading into deepColor. Linear light; put it before reflections.", """
            if (mosaicHitMaterial(uv) != 1.0 || mosaicUnderwater() > 0.5) return color;
            float d = min(mosaicWaterDepth(uv), maxDepth);
            float3 w = mosaicWorldPos(uv);
            float tm = frame.timing.x;
            float2 off = float2(sin(w.x * 1.9 + tm * 1.4) + sin(w.z * 2.7 - tm), cos(w.z * 2.1 + tm * 1.2) + cos(w.x * 3.1 + tm * 0.8)) * refraction;
            float3 under = pow(max(mosaicScene(clamp(uv + off, float2(0.0), float2(1.0))).rgb, float3(0.0)), float3(gamma));
            float3 keep = exp(-absorption * d / max(clarity, 0.01));
            return float4(lerp(deepColor, under, keep) * 0.5 + color.rgb * 0.5 * keep, color.a);""");
        add("Render pipeline", "float4 cloudComposite(float4 color, float4 layer, float2 uv, float strength = 1)", "Cloud composite",
            "Draws a Cloud layer (read from its Buffer) over the sky pixels of the image: dimmed by the clouds' transmittance, their light added.", """
            if (mosaicDepth(uv) < 1.0e5) return color;
            float3 c = color.rgb * layer.a + layer.rgb;
            return float4(lerp(color.rgb, c, strength), color.a);""");
        add("Render pipeline", "float4 packLight(float3 light, float visibility)", "Pack light + shadow",
            "Packs a colour (rgb) and a visibility (alpha) into one float4 for a Buffer: e.g. shadowed block light and the sun's shadow at 1/2 size.", """
            return float4(light, visibility);""");
        add("Render pipeline", "float3 skyAmbient(float3 normal, float skyLight = 1, float intensity = 0.6, float skyCurve = 2, float upBias = 1)", "Sky ambient",
            "Cheap light from the sky dome on a surface (no rays): the sky colour above the normal (upBias tilts it up), fading with"
                + " the sky light level to the power skyCurve (0 in caves). Use it instead of Diffuse GI on slow GPUs.", """
            return mosaicSky(normalize(normal + float3(0.0, upBias, 0.0))) * pow(clamp(skyLight, 0.0, 1.0), skyCurve) * intensity;""");
        add("Render pipeline", "float3 torchLight(float blockLight, float3 tint = float3(1.0, 0.6, 0.3), float intensity = 2, float falloff = 2.5)", "Block light",
            "Light of torches, lamps and lava from the block light level (0..1, Block light node), in the colour you pick; falloff"
                + " shapes how fast it fades from the source.", """
            return tint * pow(clamp(blockLight, 0.0, 1.0), falloff) * intensity;""");
        add("Render pipeline", "float4 diffuseGI(float3 position, float3 normal, float bounces = 1, float maxDistance = 24, float sunStrength = 2.2, float skyStrength = 1, float shadowDistance = 48, float3 sunColor = float3(1.0, 0.95, 0.88), float3 sunsetColor = float3(1.0, 0.45, 0.18), float3 moonColor = float3(0.32, 0.4, 0.62), float moonLevel = 0.06, float hitSkyAmbient = 0.3, float3 torchColor = float3(1.0, 0.6, 0.3), float torchStrength = 1.5, float glowStrength = 2, float bias = 0.03, float farGround = 1, float farDistance = 256, float3 farGroundAlbedo = float3(0.32, 0.36, 0.22))",
            "Diffuse GI (voxel paths)", "Light arriving at a surface from everywhere, one random path per pixel and frame through the"
                + " world volume (maxDistance, up to 4 bounces): sky through openings (skyStrength), sun bounced off lit blocks (its own"
                + " colours, shadowDistance), torch light and glowing blocks. Noisy by design: Accumulate into a Buffer (1/2 size)"
                + " and Denoise it, then add it to the light. No ray tracing hardware needed.", """
            if (length(position) > 4000.0) return float4(0.0, 0.0, 0.0, 1.0);
            float3 L = mosaicSunDir();
            float moon = L.y < 0.0 ? 1.0 : 0.0;
            if (L.y < 0.0) L = -L;
            float3 sunCol = lerp(sunsetColor, sunColor, smoothstep(0.0, 0.35, L.y));
            sunCol = lerp(sunCol, moonColor * moonLevel, moon) * smoothstep(0.0, 0.08, L.y) * sunStrength;
            float3 pos = position + normal * bias, nrm = normal, through = float3(1.0), sum = float3(0.0);
            float f = frame.timing.z;
            float3 h = mosaicHash33(position * 3.17 + float3(f * 0.6180339, f * 0.4142135, f * 0.7320508));
            int nb = int(clamp(bounces, 1.0, 4.0));
            for (int b = 0; b < 4; b++) {
                if (b >= nb) break;
                if (b > 0) h = mosaicHash33(h * 17.31 + float3(float(b)));
                float3 tg = normalize(abs(nrm.y) < 0.99 ? cross(nrm, float3(0.0, 1.0, 0.0)) : cross(nrm, float3(1.0, 0.0, 0.0)));
                float3 bt = cross(nrm, tg);
                float phi = 6.2831853 * h.x, cr = sqrt(h.y);
                float3 dir = normalize(tg * cos(phi) * cr + bt * sin(phi) * cr + nrm * sqrt(max(1.0 - h.y, 0.0)));
                float3 hn, sn;
                float hm, sm;
                float tt = mosaicVoxelTrace(pos, dir, maxDistance, hn, hm);
                if (tt < 0.0) {
                    // past the volume the height field decides: open sky, or distant land lit by the sun and the sky
                    float open = farGround > 0.0 && dir.y < 0.5 ? mosaicFarShadow(pos, dir, maxDistance, farDistance) : 1.0;
                    sum += through * (mosaicSky(dir) * skyStrength * open
                        + farGroundAlbedo * (sunCol * max(L.y, 0.0) + mosaicSky(float3(0.0, 1.0, 0.0)) * 0.3 * skyStrength) * (1.0 - open) * farGround);
                    break;
                }
                float3 hp = pos + dir * tt;
                float3 alb = mosaicAlbedo(hm);
                float lamp = mosaicBlockLightAt(hp + hn * 0.5), sky = mosaicSkyLightAt(hp + hn * 0.5);
                float ndl = max(dot(hn, L), 0.0);
                float vis = ndl > 0.0 && mosaicVoxelTrace(hp + hn * 0.01, L, shadowDistance, sn, sm) < 0.0 ? 1.0 : 0.0;
                float3 glow = (hm == 2.0 || hm == 13.0) ? alb * glowStrength : float3(0.0);
                sum += through * (alb * (sunCol * ndl * vis * sky + mosaicSky(hn) * hitSkyAmbient * sky * skyStrength
                    + torchColor * lamp * lamp * torchStrength) + glow);
                through *= alb;
                pos = hp + hn * 0.01;
                nrm = hn;
            }
            return float4(sum, 1.0);""");
        add("Render pipeline", "float3 voxelReflection(float3 position, float3 normal, float maxDistance = 64, float sunStrength = 3, float3 sunColor = float3(1.0, 0.95, 0.88), float shadowDistance = 48, float skyAmbient = 0.4, float3 torchColor = float3(1.0, 0.6, 0.3), float torchStrength = 1.5, float bias = 0.03)",
            "Reflection (voxels)", "What a mirror at the surface would show, traced through the world volume: lit block colours, the sky"
                + " where the ray escapes. Mix it in by Fresnel for water, glass and metal.", """
            float3 v = normalize(position - mosaicEye());
            float3 r = reflect(v, normal), hn, sn;
            float hm, sm;
            float t = mosaicVoxelTrace(position + normal * bias, r, maxDistance, hn, hm);
            if (t < 0.0) return mosaicSky(r);
            float3 hp = position + normal * bias + r * t;
            float3 L = mosaicSunDir();
            if (L.y < 0.0) L = -L;
            float ndl = max(dot(hn, L), 0.0);
            float vis = ndl > 0.0 && mosaicVoxelTrace(hp + hn * 0.01, L, shadowDistance, sn, sm) < 0.0 ? 1.0 : 0.0;
            float sky = mosaicSkyLightAt(hp + hn * 0.5), lamp = mosaicBlockLightAt(hp + hn * 0.5);
            return mosaicAlbedo(hm) * (sunColor * sunStrength * ndl * vis * sky * smoothstep(0.0, 0.08, L.y)
                + mosaicSky(hn) * skyAmbient * sky + torchColor * lamp * lamp * torchStrength);""");
        add("Render pipeline", "float3 selfGlow(float2 uv, float3 albedo, float strength = 2, float lavaStrength = 2)", "Emission",
            "Light a surface gives off itself: light-source blocks (strength) and lava (lavaStrength) seen at this pixel glow in their own colour.", """
            float m = mosaicHitMaterial(uv);
            return m == 13.0 ? albedo * strength : (m == 2.0 ? albedo * lavaStrength : float3(0.0));""");
        add("Render pipeline", "float4 litSurface(float2 uv, float3 albedo, float3 light, float3 glow = float3(0.0), float skyGamma = 2.2, float skyBrightness = 1)", "Combine (shade)",
            "The lit image in linear HDR: albedo times the sum of the lights, plus emission; the sky keeps the game's own sky (made"
                + " linear with skyGamma, scaled by skyBrightness).", """
            if (mosaicDepth(uv) >= 1.0e5) return float4(pow(max(mosaicScene(uv).rgb, float3(0.0)), float3(skyGamma)) * skyBrightness, 1.0);
            return float4(albedo * light + glow, 1.0);""");
        add("Render pipeline", "float4 reflectiveSurface(float4 color, float2 uv, float material = 1, float waves = 1, float strength = 1, float waveScale = 1, float waveSpeed = 1, float waveHeight = 0.08, float maxDistance = 64, float f0 = 0.02, float3 sunColor = float3(1.6, 1.5, 1.4), float skyAmbient = 0.4, float minLight = 0.05, float shadowDistance = 48)",
            "Reflective surface (water)", "Mirror reflections traced through the world volume on one material (1 water, 10 ice, 11 glass,"
                + " 12 metal), mixed in by Fresnel (f0); on water the normal moves with waves (scale, speed, height). Works on linear"
                + " (before Tone map) or display colour.", """
            float m = mosaicHitMaterial(uv);
            if (mosaicDepth(uv) >= 1.0e5 || m != floor(material + 0.5)) return color;
            float3 p = mosaicHitPos(uv), n = mosaicNormal(uv);
            if (waves > 0.0 && n.y > 0.5) {
                float3 w = mosaicWorldPos(uv) * waveScale;
                float t = frame.timing.x * waveSpeed;
                float hx = sin(w.x * 1.7 + t * 1.3) * 0.5 + sin(w.z * 2.3 - t * 1.1 + w.x * 0.7) * 0.35 + sin((w.x + w.z) * 4.1 + t * 2.1) * 0.15;
                float hz = cos(w.z * 1.9 + t * 1.2) * 0.5 + cos(w.x * 2.1 + t * 0.9 - w.z * 0.6) * 0.35 + cos((w.x - w.z) * 3.7 - t * 1.7) * 0.15;
                n = normalize(float3(-hx * waveHeight * waves, 1.0, -hz * waveHeight * waves));
            }
            float3 v = normalize(p - mosaicEye());
            float3 r = reflect(v, n), hn, sn;
            if (r.y < 0.02 && n.y > 0.5) r.y = 0.02;
            float hm, sm;
            float3 o = p + n * 0.05;
            float th = mosaicVoxelTrace(o, normalize(r), maxDistance, hn, hm);
            float3 refl = mosaicSky(normalize(r));
            if (th >= 0.0) {
                float3 hp = o + normalize(r) * th;
                float3 L = mosaicSunDir();
                if (L.y < 0.0) L = -L;
                float ndl = max(dot(hn, L), 0.0);
                float vis = ndl > 0.0 && mosaicVoxelTrace(hp + hn * 0.01, L, shadowDistance, sn, sm) < 0.0 ? 1.0 : 0.0;
                float sky = mosaicSkyLightAt(hp + hn * 0.5);
                refl = mosaicAlbedo(hm) * (sunColor * ndl * vis * sky + mosaicSky(hn) * skyAmbient * sky + minLight);
            }
            float fres = f0 + (1.0 - f0) * pow(1.0 - max(dot(-v, n), 0.0), 5.0);
            return float4(lerp(color.rgb, refl, clamp(fres * strength, 0.0, 1.0)), color.a);""");
        add("Render pipeline", "float3 sunLightRT(float3 position, float3 normal, float intensity = 2.2, float3 sunColor = float3(1.0, 0.95, 0.88), float3 sunsetColor = float3(1.0, 0.45, 0.18), float sunsetHeight = 0.35, float3 moonColor = float3(0.32, 0.4, 0.62), float moonLevel = 0.06, float horizonFade = 0.08, float bias = 0.02, float biasPerBlock = 0.001, float visibility = -1)",
            "Sun & moon light (RT)", "Sun & moon light with an exact shadow ray through the real scene geometry (hardware ray tracing:"
                + " an RTX-class GPU); the same colours and fades as Sun & moon light.", """
            float3 L = mosaicSunDir();
            float moon = L.y < 0.0 ? 1.0 : 0.0;
            if (L.y < 0.0) L = -L;
            float ndl = max(dot(normal, L), 0.0);
            if (ndl <= 0.0 || length(position) > 4000.0) return float3(0.0);
            float vis = visibility >= 0.0 ? visibility : mosaicShadow(position + normal * (bias + length(position) * biasPerBlock), L);
            float3 col = lerp(sunsetColor, sunColor, smoothstep(0.0, sunsetHeight, L.y));
            col = lerp(col, moonColor * moonLevel, moon);
            return col * ndl * vis * intensity * smoothstep(0.0, horizonFade, L.y);""");
        add("Render pipeline", "float sunShadowRT(float3 position, float3 normal, float bias = 0.02, float biasPerBlock = 0.001, float sunAngularRadius = 0.02)",
            "Sun shadow (RT)", "1 where the sun (the moon at night) reaches a surface, 0 in shadow, by a hardware shadow ray through the real scene"
                + " geometry; sunAngularRadius softens the edges (a new point of the disc every frame). Wire it into Sun & moon light (RT)"
                + " and Sun specular (visibility), or into a 1/2 Buffer with Pack light + shadow.", """
            float3 L = mosaicSunDir();
            if (L.y < 0.0) L = -L;
            if (dot(normal, L) <= 0.0 || length(position) > 4000.0) return 0.0;
            if (sunAngularRadius > 0.0) {
                float3 jh = mosaicHash33(position * 7.13 + float3(frame.timing.z * 0.6180339, frame.timing.z * 0.4142135, 0.0));
                float3 jt = normalize(abs(L.y) < 0.99 ? cross(L, float3(0.0, 1.0, 0.0)) : cross(L, float3(1.0, 0.0, 0.0)));
                float3 jb = cross(L, jt);
                float ja = jh.y * 6.2831853, jr = sqrt(jh.x) * sunAngularRadius;
                L = normalize(L + (jt * cos(ja) + jb * sin(ja)) * jr);
            }
            return mosaicShadow(position + normal * (bias + length(position) * biasPerBlock), L);""");
        add("Render pipeline", "float4 diffuseGIRT(float3 position, float3 normal, float maxDistance = 64, float sunStrength = 2.2, float skyStrength = 1, float3 sunColor = float3(1.0, 0.95, 0.88), float3 sunsetColor = float3(1.0, 0.45, 0.18), float3 moonColor = float3(0.32, 0.4, 0.62), float moonLevel = 0.06, float hitSunShare = 0.6, float hitSkyAmbient = 0.3, float3 unknownAlbedo = float3(0.4), float3 torchColor = float3(1.0, 0.6, 0.3), float torchStrength = 1.5, float glowStrength = 2, float bias = 0.03, float farGround = 1, float farDistance = 256, float3 farGroundAlbedo = float3(0.32, 0.36, 0.22))",
            "Diffuse GI (RT)", "One-bounce light from a hardware ray per pixel and frame through the real scene geometry; the hit is shaded"
                + " with the world volume's block colour (unknownAlbedo outside it), a shadow ray toward the sun and its sky light."
                + " Accumulate and Denoise it like Diffuse GI. Needs hardware ray tracing.", """
            if (length(position) > 4000.0) return float4(0.0, 0.0, 0.0, 1.0);
            float3 L = mosaicSunDir();
            float moon = L.y < 0.0 ? 1.0 : 0.0;
            if (L.y < 0.0) L = -L;
            float3 sunCol = lerp(sunsetColor, sunColor, smoothstep(0.0, 0.35, L.y));
            sunCol = lerp(sunCol, moonColor * moonLevel, moon) * smoothstep(0.0, 0.08, L.y) * sunStrength;
            float f = frame.timing.z;
            float3 h = mosaicHash33(position * 3.17 + float3(f * 0.6180339, f * 0.4142135, f * 0.7320508));
            float3 tg = normalize(abs(normal.y) < 0.99 ? cross(normal, float3(0.0, 1.0, 0.0)) : cross(normal, float3(1.0, 0.0, 0.0)));
            float3 bt = cross(normal, tg);
            float phi = 6.2831853 * h.x, cr = sqrt(h.y);
            float3 dir = normalize(tg * cos(phi) * cr + bt * sin(phi) * cr + normal * sqrt(max(1.0 - h.y, 0.0)));
            float3 o = position + normal * bias;
            float t = mosaicTrace(o, dir, maxDistance);
            if (t < 0.0) {
                float open = farGround > 0.0 && dir.y < 0.5 ? mosaicFarShadow(o, dir, maxDistance, farDistance) : 1.0;
                return float4(mosaicSky(dir) * skyStrength * open
                    + farGroundAlbedo * (sunCol * max(L.y, 0.0) + mosaicSky(float3(0.0, 1.0, 0.0)) * 0.3 * skyStrength) * (1.0 - open) * farGround, 1.0);
            }
            float3 hp = o + dir * t;
            float m = mosaicMaterialAt(hp + dir * 0.05);
            float3 alb = m >= 2.0 ? mosaicAlbedo(m) : unknownAlbedo;
            float sky = mosaicSkyLightAt(hp - dir * 0.3), lamp = mosaicBlockLightAt(hp - dir * 0.3);
            float vis = mosaicShadow(hp - dir * 0.02, L);
            float3 glow = (m == 2.0 || m == 13.0) ? alb * glowStrength : float3(0.0);
            return float4(alb * (sunCol * hitSunShare * vis * sky + mosaicSky(-dir) * hitSkyAmbient * sky * skyStrength
                + torchColor * lamp * lamp * torchStrength) + glow, 1.0);""");
        add("Render pipeline", "float4 tonemap(float4 color, float exposure = 0, float curve = 0, float gamma = 2.2, float whitePoint = 11.2, float saturation = 1)", "Tone map",
            "Linear HDR light to the screen: exposure in stops, then a curve (0 ACES, 1 Reinhard, 2 Hable filmic with whitePoint,"
                + " 3 exponential, 4 clip), saturation and the display gamma. The last step of a renderer of your own.", """
            float3 c = max(color.rgb, float3(0.0)) * exp2(exposure);
            int k = int(curve + 0.5);
            if (k == 0) c = (c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14);
            else if (k == 1) c = c / (1.0 + dot(c, float3(0.2126, 0.7152, 0.0722)));
            else if (k == 2) {
                float3 x = c * 2.0;
                float wp = whitePoint;
                float white = (wp * (0.15 * wp + 0.05) + 0.004) / (wp * (0.15 * wp + 0.5) + 0.06) - 0.0666667;
                c = ((x * (0.15 * x + 0.05) + 0.004) / (x * (0.15 * x + 0.5) + 0.06) - 0.0666667) / white;
            }
            else if (k == 3) c = float3(1.0) - exp(-c);
            float l = dot(c, float3(0.2126, 0.7152, 0.0722));
            c = lerp(float3(l), c, saturation);
            return float4(pow(clamp(c, float3(0.0), float3(1.0)), float3(1.0 / max(gamma, 0.1))), color.a);""");
    }

    /**
     * The parts of Minecraft's picture, one node each (category "Minecraft parts"): Sky, Water, Lava, Leaves, Plants,
     * Stone, Dirt and grass, Wood, Sand and gravel, Snow, Ice, Glass, Metal, Light sources, Other blocks, All blocks,
     * Not blocks (entities, particles, the hand) and the underwater view. Each one changes only the pixels of its part:
     * wire your own shader for the part into look (and raise lookAmount), or adjust it with tint, brightness, saturation
     * and contrast; strength fades the whole change. Chain them between Scene and Output (the Scene panel lists them).
     */
    public record Part(String name, String label, String mask, String help) {}

    public static final List<Part> PARTS = List.of(
        new Part("partSky", "Sky", "mosaicDepth(uv) >= 1.0e5 ? 1.0 : 0.0", "The sky: every pixel where no block or entity was hit (sun, moon, stars, the game's clouds)."),
        new Part("partWater", "Water", "(mosaicHitMaterial(uv) == 1.0 ? 1.0 : (throughSurface > 0.5 ? step(0.001, mosaicWaterDepth(uv)) : 0.0))",
            "Water surfaces (throughSurface 1 also finds water the depth does not stop at - slower: a march per pixel)."),
        new Part("partLava", "Lava", "(mosaicHitMaterial(uv) == 2.0 ? 1.0 : (throughSurface > 0.5 ? step(0.001, mosaicLavaDepth(uv)) : 0.0))",
            "Lava surfaces (throughSurface 1: a march per pixel, slower)."),
        new Part("partLeaves", "Leaves", "mosaicHitMaterial(uv) == 5.0 ? 1.0 : 0.0", "Leaves of every tree."),
        new Part("partPlants", "Plants and flowers", "mosaicHitMaterial(uv) == 6.0 ? 1.0 : 0.0", "Grass, ferns, flowers, crops, vines, cactus, bamboo."),
        new Part("partStone", "Stone and ore", "mosaicHitMaterial(uv) == 3.0 ? 1.0 : 0.0", "Stone, deepslate, ores, bricks, terracotta."),
        new Part("partDirt", "Dirt and grass blocks", "mosaicHitMaterial(uv) == 4.0 ? 1.0 : 0.0", "Grass blocks, dirt, podzol, mud, moss."),
        new Part("partWood", "Wood", "mosaicHitMaterial(uv) == 7.0 ? 1.0 : 0.0", "Logs, planks, fences, doors, chests."),
        new Part("partSand", "Sand and gravel", "mosaicHitMaterial(uv) == 8.0 ? 1.0 : 0.0", "Sand, red sand, gravel."),
        new Part("partSnow", "Snow", "mosaicHitMaterial(uv) == 9.0 ? 1.0 : 0.0", "Snow layers and blocks, powder snow."),
        new Part("partIce", "Ice", "mosaicHitMaterial(uv) == 10.0 ? 1.0 : 0.0", "Ice, packed and blue ice."),
        new Part("partGlass", "Glass", "mosaicHitMaterial(uv) == 11.0 ? 1.0 : 0.0", "Glass blocks and panes, stained glass."),
        new Part("partMetal", "Metal", "mosaicHitMaterial(uv) == 12.0 ? 1.0 : 0.0", "Iron, gold, copper, netherite, anvils, chains."),
        new Part("partLights", "Light sources", "mosaicHitMaterial(uv) == 13.0 ? 1.0 : 0.0", "Torches, lanterns, glowstone, lamps, fire."),
        new Part("partOther", "Other blocks", "mosaicHitMaterial(uv) == 14.0 ? 1.0 : 0.0", "Every block that is not one of the parts above."),
        new Part("partBlocks", "All blocks", "(mosaicDepth(uv) < 1.0e5 && (mosaicHitMaterial(uv) >= 1.0 || mosaicDepth(uv) >= maxDistance)) ? 1.0 : 0.0",
            "Every block of the world (terrain, buildings, water and lava), the far land beyond maxDistance (the reach of the world volume) included."),
        new Part("partNotBlocks", "Entities, particles and hand", "(mosaicDepth(uv) < 1.0e5 && mosaicDepth(uv) < maxDistance && mosaicHitMaterial(uv) == 0.0) ? 1.0 : 0.0",
            "What is in front of the camera but is not a block: mobs, players, items, particles, the hand (within maxDistance, the reach of the world volume)."),
        new Part("partUnderwater", "Underwater view", "mosaicUnderwater()", "The whole picture while the camera is under water."),
        new Part("partClouds", "Clouds", "(mosaicDepth(uv) < 1.0e5 && mosaicWorldPos(uv).y > cloudHeight - 0.6 && mosaicWorldPos(uv).y < cloudHeight + cloudThickness + 0.6 && mosaicHitMaterial(uv) < 1.0) ? 1.0 : 0.0",
            "The game's clouds: what is seen at the cloud layer's height that is not a block (cloudHeight 192.33 and cloudThickness 4 like the game)."));

    static {
        for (Part p : PARTS) {
            boolean dist = p.mask().contains("maxDistance"), clouds = p.mask().contains("cloudHeight"), through = p.mask().contains("throughSurface");
            String extra = (dist ? ", float maxDistance = 48" : "") + (clouds ? ", float cloudHeight = 192.33, float cloudThickness = 4" : "")
                + (through ? ", float throughSurface = 0" : "");
            add("Minecraft parts", "float4 " + p.name() + "(float4 color, float2 uv, float4 look = float4(0.0, 0.0, 0.0, 1.0), float lookAmount = 0, float3 tint = float3(1.0, 1.0, 1.0),"
                    + " float brightness = 1, float saturation = 1, float contrast = 1, float contrastPivot = 0.5, float strength = 1" + extra + ")",
                p.label(), p.help() + " Wire your shader for this part into look and set lookAmount to 1, or adjust it with tint,"
                    + " brightness, saturation and contrast; strength fades the change.", """
                float m = clamp(%s, 0.0, 1.0) * strength;
                if (m <= 0.0) return color;
                float3 c = lerp(color.rgb, look.rgb, clamp(lookAmount, 0.0, 1.0)) * tint * brightness;
                float l = dot(c, float3(0.2126, 0.7152, 0.0722));
                c = lerp(float3(l), c, saturation);
                c = (c - float3(contrastPivot)) * contrast + float3(contrastPivot);
                return float4(lerp(color.rgb, max(c, float3(0.0)), m), color.a);""".formatted(p.mask()));
            add("Minecraft parts", "float " + p.name() + "Mask(float2 uv" + extra + ")", p.label() + " (mask)",
                "1 where the pixel shows " + p.label().toLowerCase(java.util.Locale.ROOT) + ", 0 elsewhere: to mix your own nodes by part.",
                "return clamp(" + p.mask() + ", 0.0, 1.0);");
        }
    }

    /** A ready look for a part: values of its inputs (tint, brightness, saturation, contrast, strength...). */
    public record PartLook(String part, String label, Map<String, double[]> values) {}

    private static PartLook look(String part, String label, Object... kv) {
        Map<String, double[]> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], (double[]) kv[i + 1]);
        return new PartLook(part, label, m);
    }

    private static double[] v(double... d) { return d; }

    /** The built-in looks of every part (Scene > right click a part > Look). */
    public static final List<PartLook> PART_LOOKS = List.of(
        look("partSky", "Sunset glow", "tint", v(1.15, 0.85, 0.7), "saturation", v(1.3)),
        look("partSky", "Deep blue", "tint", v(0.75, 0.9, 1.25), "saturation", v(1.25), "contrast", v(1.1)),
        look("partSky", "Overcast", "saturation", v(0.25), "brightness", v(0.85)),
        look("partWater", "Tropical", "tint", v(0.65, 1.15, 1.1), "saturation", v(1.4), "brightness", v(1.1)),
        look("partWater", "Murky swamp", "tint", v(0.75, 0.85, 0.55), "saturation", v(0.7), "brightness", v(0.8)),
        look("partWater", "Deep ocean", "tint", v(0.55, 0.7, 1.15), "brightness", v(0.8), "contrast", v(1.15)),
        look("partLava", "Hotter", "tint", v(1.2, 0.9, 0.6), "brightness", v(1.4), "saturation", v(1.2)),
        look("partLava", "Cooling crust", "brightness", v(0.75), "contrast", v(1.3)),
        look("partLeaves", "Autumn", "tint", v(1.45, 0.85, 0.35), "saturation", v(1.3)),
        look("partLeaves", "Lush", "tint", v(0.85, 1.15, 0.8), "saturation", v(1.35)),
        look("partLeaves", "Pale winter", "saturation", v(0.4), "brightness", v(1.1)),
        look("partPlants", "Vivid flowers", "saturation", v(1.6), "contrast", v(1.1)),
        look("partPlants", "Dry", "tint", v(1.15, 1.0, 0.7), "saturation", v(0.6)),
        look("partStone", "Cool stone", "tint", v(0.9, 0.95, 1.08), "contrast", v(1.1)),
        look("partStone", "Warm sandstone", "tint", v(1.1, 1.0, 0.85)),
        look("partDirt", "Rich soil", "tint", v(1.05, 0.95, 0.85), "saturation", v(1.25), "contrast", v(1.08)),
        look("partWood", "Weathered", "saturation", v(0.6), "brightness", v(0.9)),
        look("partSand", "White beach", "tint", v(1.05, 1.05, 1.0), "brightness", v(1.12), "saturation", v(0.8)),
        look("partSnow", "Blue shade", "tint", v(0.92, 0.97, 1.1)),
        look("partIce", "Glacier", "tint", v(0.8, 0.95, 1.15), "saturation", v(1.3)),
        look("partGlass", "Tinted", "tint", v(0.85, 0.95, 1.05), "contrast", v(1.1)),
        look("partMetal", "Polished", "contrast", v(1.25), "brightness", v(1.1)),
        look("partLights", "Warm glow", "tint", v(1.2, 1.0, 0.75), "brightness", v(1.5)),
        look("partLights", "Cold neon", "tint", v(0.75, 0.95, 1.3), "brightness", v(1.5), "saturation", v(1.3)),
        look("partBlocks", "Film", "saturation", v(0.85), "contrast", v(1.12)),
        look("partBlocks", "Vibrant", "saturation", v(1.3), "contrast", v(1.05)),
        look("partBlocks", "Noir", "saturation", v(0.0), "contrast", v(1.3)),
        look("partNotBlocks", "Highlight mobs", "brightness", v(1.25), "saturation", v(1.2)),
        look("partNotBlocks", "Silhouettes", "brightness", v(0.15), "saturation", v(0.0)),
        look("partUnderwater", "Clear", "tint", v(0.85, 1.0, 1.05), "contrast", v(1.1)),
        look("partUnderwater", "Deep murk", "tint", v(0.5, 0.7, 0.75), "brightness", v(0.7)),
        look("partClouds", "Sunset clouds", "tint", v(1.25, 0.82, 0.62), "saturation", v(1.2)),
        look("partClouds", "Storm", "brightness", v(0.55), "saturation", v(0.4), "contrast", v(1.15)),
        look("partClouds", "Pastel", "tint", v(1.0, 0.9, 1.05), "contrast", v(0.85)));

    /** The looks of one part. */
    public static List<PartLook> looksOf(String part) { return PART_LOOKS.stream().filter(l -> l.part().equals(part)).toList(); }

    /** The part a function node stands for, or null. */
    public static Part part(String functionName) {
        if (functionName == null) return null;
        for (Part p : PARTS) if (functionName.equals(p.name()) || functionName.equals(p.name() + "Mask")) return p;
        return null;
    }

    /** Every built-in effect, in palette order. */
    public static List<MosaicFunction> all() { return new ArrayList<>(ALL.values()); }

    public static MosaicFunction get(String name) { return ALL.get(name); }

    /** True when a function is a built-in effect with its original code (the preview has a CPU twin for it). */
    public static boolean isStock(MosaicFunction f) {
        MosaicFunction s = ALL.get(f.name());
        return s != null && s.glsl().equals(f.glsl()) && s.signature().equals(f.signature());
    }
}
