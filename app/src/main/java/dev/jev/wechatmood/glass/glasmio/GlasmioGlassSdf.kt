/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * Portions retain their upstream Kyant / AndroidLiquidGlass attribution.
 * SPDX-License-Identifier: Apache-2.0
 *
 * Adapted from NEORUAA/Glasmio glasmio-glass. Compose APIs were removed;
 * Glasmio AGSL and scalar glass optics remain portable to Android Views.
 * Modified for 言外 p117 native-view rendering.
 */

package dev.jev.wechatmood.glass.glasmio

private const val GlasmioGlassSafeNormal = """
float2 nativeGlassSafeNormal(float2 v) {
    return v / max(length(v), 0.000001);
}
"""

private const val GlasmioGlassRoundedDistance = """
    float expandedRadius = radius * 1.5286649465560913;
    float2 curvature = clamp(2.8915570351735034 -
        1.4457785175867517 * (extent * 2.0) / expandedRadius, 0.0, 1.0);
    float baseRadius = mix(expandedRadius, radius, max(curvature.x, curvature.y));
    float2 edge = abs(local) - extent;
    circle = edge + baseRadius;
    float interior = min(max(circle.x, circle.y), 0.0);
    float2 z = max((edge + expandedRadius) / expandedRadius, 0.0);
    float largest = max(z.x, z.y);
    float t = largest > 0.0 ? clamp(min(z.x, z.y) / largest, 0.0, 1.0) : 0.0;
    float d = length(z);
    float polynomial = ((((-0.926054 * t + 3.15601) * t - 3.64122) * t +
        1.26803) * t + 0.268531) * t * t;
    float raw = d + 1.0 - 1.0 / (1.0 - polynomial * clamp(d, 0.0, 1.0));
    float alternate = 0.3458344340324402 +
        0.6541655659675598 * length(max(1.5286649465560913 * z - 0.528665, 0.0));
    float weight = clamp((z.y > z.x ? 1.0 : -1.0) * (t - 1.0) + 0.5, 0.0, 1.0);
    float corrected = mix(mix(raw, alternate, curvature.x), mix(raw, alternate, curvature.y), weight);
    float distance = interior + expandedRadius * float(half(corrected - 1.0));
"""

private const val GlasmioGlassRoundedNormal = """
    float2 positiveNormal = nativeGlassSafeNormal(max(circle, 0.0));
    if (positiveNormal.x + positiveNormal.y <= 0.0)
        positiveNormal = circle.x > circle.y ? float2(1.0, 0.0) : float2(0.0, 1.0);
    float2 normal = positiveNormal * float2(local.x < 0.0 ? -1.0 : 1.0, local.y < 0.0 ? -1.0 : 1.0);
"""

private const val GlasmioGlassSquareNormal = """        float2 edge = abs(point) - halfExtent;
        float2 signs = float2(point.x < 0.0 ? -1.0 : 1.0, point.y < 0.0 ? -1.0 : 1.0);
        float2 normal = signs * (edge.x > edge.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
"""

private const val GlasmioGlassRoundedAxes = """    float2 r = max(abs(radii), float2(0.001));
    float radius = min(r.x, r.y);
    float2 inverseAxis = radius / r;
    float2 local = point * inverseAxis;
    float2 extent = halfExtent * inverseAxis;
    float2 circle;
"""

internal const val GlasmioGlassSdfFunctions = GlasmioGlassSafeNormal + """
float3 nativeGlassRoundedField(float2 point, float2 halfExtent, float2 radii, float normalMix) {
    if (min(abs(radii.x), abs(radii.y)) <= 0.000001) {
""" + GlasmioGlassSquareNormal + """        float2 oval = nativeGlassSafeNormal(float2(point.x, point.y * halfExtent.x / max(halfExtent.y, 0.000001)));
        return float3(max(edge.x, edge.y), nativeGlassSafeNormal(mix(normal, oval, normalMix)));
    }
""" + GlasmioGlassRoundedAxes + GlasmioGlassRoundedDistance + GlasmioGlassRoundedNormal + """    float2 oval = nativeGlassSafeNormal(float2(local.x, local.y * extent.x / max(extent.y, 0.000001)));
    normal = nativeGlassSafeNormal(mix(normal, oval, normalMix));
    // The native field transforms this normalized gradient without a second normalization.
    return float3(distance, normal * inverseAxis);
}
"""

/** A CASDF union uses the continuous boundary normal for every element. */
internal const val GlasmioGlassUnionSdfFunctions = GlasmioGlassSdfFunctions + """
float3 nativeGlassUnionBoundaryField(float2 point, float2 halfExtent, float2 radii) {
    if (min(abs(radii.x), abs(radii.y)) <= 0.000001) {
""" + GlasmioGlassSquareNormal + """        return float3(max(edge.x, edge.y), nativeGlassSafeNormal(normal));
    }
""" + GlasmioGlassRoundedAxes + GlasmioGlassRoundedDistance + GlasmioGlassRoundedNormal + """    return float3(distance, nativeGlassSafeNormal(normal) * inverseAxis);
}
"""

/** Negative inside, matching the native SDF gradient's [-1, 0, 10] distance convention. */
internal const val GlasmioGlassSdfShader = GlasmioGlassSdfFunctions + """
uniform float2 size;
uniform float4 cornerRadii;
float radiusAt(float2 p) {
    return p.y < size.y * 0.5
        ? (p.x < size.x * 0.5 ? cornerRadii.x : cornerRadii.y)
        : (p.x < size.x * 0.5 ? cornerRadii.w : cornerRadii.z);
}
float3 glassField(float2 p, float normalMix) {
    return nativeGlassRoundedField(p - size * 0.5, size * 0.5, float2(radiusAt(p)), normalMix);
}
float glassDistance(float2 p) { return glassField(p, 0.0).x; }
float2 glassNormal(float2 p) { return glassField(p, 0.0).yz; }
float2 glassDepthNormal(float2 p, float normalMix) { return glassField(p, normalMix).yz; }
"""

internal const val GlasmioGlassBoundaryField = """
float3 glassBoundaryField(float2 p) {
    float2 halfExtent = size * 0.5;
    float2 point = p - halfExtent;
    float radius = radiusAt(p);
    if (radius <= 0.000001) {
""" + GlasmioGlassSquareNormal + """        return float3(max(edge.x, edge.y), normal);
    }
    radius = max(radius, 0.001);
    float2 extent = halfExtent;
    float2 local = point;
    float2 circle;
""" + GlasmioGlassRoundedDistance + GlasmioGlassRoundedNormal + """    return float3(distance, nativeGlassSafeNormal(normal));
}
"""

/** The active Tab asks for the boundary normal only. Every sampled corner uses one positive scalar radius. */
internal const val GlasmioControlUniformRoundedField = GlasmioGlassSafeNormal + """
uniform float2 size;
uniform float4 cornerRadii;
float nativeControlUniformRoundedDistance(float2 local, out float2 circle) {
    float2 extent = size * 0.5;
    float radius = max(cornerRadii.x, 0.001);
""" + GlasmioGlassRoundedDistance + """    return distance;
}
float glassDistance(float2 p) {
    float2 circle;
    return nativeControlUniformRoundedDistance(p - size * 0.5, circle);
}
float3 glassField(float2 p, float normalMix) {
    float2 local = p - size * 0.5;
    float2 circle;
    float distance = nativeControlUniformRoundedDistance(local, circle);
""" + GlasmioGlassRoundedNormal + """    return float3(distance, nativeGlassSafeNormal(normal));
}
"""
