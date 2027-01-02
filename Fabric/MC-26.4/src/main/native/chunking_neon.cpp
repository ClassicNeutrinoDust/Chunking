#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

#if defined(__clang__)
#pragma STDC FP_CONTRACT OFF
#endif

#define CHUNKING_FORCEINLINE __attribute__((always_inline)) inline
#define CHUNKING_EXPORT __attribute__((visibility("default")))

extern "C" {

// ---- 1. CPU feature check ----

// ARM64 always has NEON; compiled without libc/libm/libstdc++ dependencies.
CHUNKING_EXPORT int32_t chunking_avx2_cpu_supported() {
    return 1;
}

// ---- 2. Shared ABI structs & math helpers ----

struct alignas(32) OctaveDesc {
    double factor;
    double scale;
    double xo;
    double yo;
    double zo;
    double _pad;
    uint8_t perm[512];
};

struct alignas(32) BlendedOctaveDesc {
    double xzScale;
    double yFactor;
    double smearYScale;
    double invWeight;
    double xo;
    double yo;
    double zo;
    double invSmearYScale;
    uint8_t perm[512];
};

struct alignas(32) FlatRTreeNode {
    int32_t lo[6];
    int64_t offsetSq;
    int32_t hi[6];
    int32_t childStart;
    int32_t childEnd;
};

static_assert(sizeof(OctaveDesc) == 576, "OctaveDesc must be 576 bytes");
static_assert(sizeof(BlendedOctaveDesc) == 576, "BlendedOctaveDesc must be 576 bytes");
static_assert(sizeof(FlatRTreeNode) == 64, "FlatRTreeNode must be 64 bytes");
static_assert(offsetof(FlatRTreeNode, offsetSq) == 24, "FlatRTreeNode::offsetSq must be at offset 24");
static_assert(offsetof(FlatRTreeNode, childStart) == 56, "FlatRTreeNode::childStart must be at offset 56");

static const double GX[16] = { 1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0 };
static const double GY[16] = { 1,  1,-1, -1, 0,  0, 0,  0, 1,-1, 1,-1, 1,-1,  1,-1 };
static const double GZ[16] = { 0,  0, 0,  0, 1,  1,-1, -1, 1, 1,-1,-1, 0, 1,  0,-1 };
static const double SHIFT_UP_EPSILON = 1.0000000116860974E-7;

static CHUNKING_FORCEINLINE int32_t fast_floor(double v) {
    int32_t i = (int32_t)v;
    return v < (double)i ? i - 1 : i;
}

static CHUNKING_FORCEINLINE double wrap_coord(double v) {
    if (v > -1.6777215E7 && v < 1.6777215E7) return v;
    return v - __builtin_floor(v / 3.3554432E7 + 0.5) * 3.3554432E7;
}

static CHUNKING_FORCEINLINE double smoothstep_d(double t) {
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

static CHUNKING_FORCEINLINE double lerp_d(double t, double a, double b) {
    return a + t * (b - a);
}

static CHUNKING_FORCEINLINE double grad_dot(int h, double x, double y, double z) {
    const int g = h & 15;
    return GX[g] * x + GY[g] * y + GZ[g] * z;
}

static CHUNKING_FORCEINLINE double eval_8corners(
    const uint8_t* p, int32_t p00, int32_t p01, int32_t p10, int32_t p11, int32_t z0,
    double xf, double wy, double zf, double u, double v, double w
) {
    const double g000 = grad_dot(p[p00 + z0],     xf,       wy,       zf);
    const double g100 = grad_dot(p[p10 + z0],     xf - 1.0, wy,       zf);
    const double g010 = grad_dot(p[p01 + z0],     xf,       wy - 1.0, zf);
    const double g110 = grad_dot(p[p11 + z0],     xf - 1.0, wy - 1.0, zf);
    const double g001 = grad_dot(p[p00 + z0 + 1], xf,       wy,       zf - 1.0);
    const double g101 = grad_dot(p[p10 + z0 + 1], xf - 1.0, wy,       zf - 1.0);
    const double g011 = grad_dot(p[p01 + z0 + 1], xf,       wy - 1.0, zf - 1.0);
    const double g111 = grad_dot(p[p11 + z0 + 1], xf - 1.0, wy - 1.0, zf - 1.0);

    const double x00 = lerp_d(u, g000, g100);
    const double x10 = lerp_d(u, g010, g110);
    const double x01 = lerp_d(u, g001, g101);
    const double x11 = lerp_d(u, g011, g111);
    return lerp_d(w, lerp_d(v, x00, x10), lerp_d(v, x01, x11));
}

struct ColumnXZ {
    double xf, zf, u, w;
    int32_t pX0, pX1, z0;
};

static CHUNKING_FORCEINLINE ColumnXZ prepare_column_xz(
    const uint8_t* p, double xCoord, double zCoord, double xo, double zo
) {
    ColumnXZ c;
    const double gx = wrap_coord(xCoord) + xo;
    const double gz = wrap_coord(zCoord) + zo;
    const int32_t xi = fast_floor(gx);
    const int32_t zi = fast_floor(gz);
    c.xf = gx - (double)xi;
    c.zf = gz - (double)zi;
    c.u = smoothstep_d(c.xf);
    c.w = smoothstep_d(c.zf);
    c.pX0 = p[xi & 255];
    c.pX1 = p[(xi & 255) + 1];
    c.z0 = zi & 255;
    return c;
}

// ---- 3. Normal Perlin noise ----

CHUNKING_EXPORT int32_t chunking_normal_col_abi_version() {
    return 2;
}

CHUNKING_EXPORT void chunking_avx2_normal_col(
    const OctaveDesc* octs, int32_t numOctaves,
    double xFixed, const int32_t* by, int32_t startIdx, double yScale, double zFixed,
    double* out, int32_t totalCount
) {
    if (startIdx < 0) startIdx = 0;
    const int32_t count = totalCount - startIdx;
    if (count <= 0) return;
    by += startIdx;
    out += startIdx;
    for (int32_t i = 0; i < count; i++) out[i] = 0.0;
    for (int32_t o = 0; o < numOctaves; o++) {
        const OctaveDesc& od = octs[o];
        const double factor = od.factor;
        const double scale = od.scale;
        const uint8_t* p = od.perm;
        const ColumnXZ xz = prepare_column_xz(p, xFixed * factor, zFixed * factor, od.xo, od.zo);
        const double yStep = yScale * factor;
        const double yo = od.yo;

        for (int32_t i = 0; i < count; i++) {
            const double gy = wrap_coord((double)by[i] * yStep) + yo;
            const int32_t yi = fast_floor(gy);
            const double yf = gy - (double)yi;
            const int y0 = yi & 255;
            out[i] += eval_8corners(
                p, p[xz.pX0 + y0], p[xz.pX0 + y0 + 1], p[xz.pX1 + y0], p[xz.pX1 + y0 + 1],
                xz.z0, xz.xf, yf, xz.zf, xz.u, smoothstep_d(yf), xz.w) * scale;
        }
    }
}

CHUNKING_EXPORT void chunking_avx2_normal_batch3d_int(
    const OctaveDesc* octs, int32_t numOctaves,
    const int32_t* bx, const int32_t* by, const int32_t* bz,
    double xzScale, double yScale, double* out, int32_t count
) {
    for (int32_t i = 0; i < count; i++) out[i] = 0.0;
    for (int32_t o = 0; o < numOctaves; o++) {
        const OctaveDesc& od = octs[o];
        const double xzMul = xzScale * od.factor;
        const double yMul = yScale * od.factor;
        const double scale = od.scale;
        const double xo = od.xo, yo = od.yo, zo = od.zo;
        const uint8_t* p = od.perm;

        for (int32_t i = 0; i < count; i++) {
            const double gx = wrap_coord((double)bx[i] * xzMul) + xo;
            const double gy = wrap_coord((double)by[i] * yMul) + yo;
            const double gz = wrap_coord((double)bz[i] * xzMul) + zo;
            const int32_t xi = fast_floor(gx), yi = fast_floor(gy), zi = fast_floor(gz);
            const double xf = gx - (double)xi, yf = gy - (double)yi, zf = gz - (double)zi;
            const int x0 = xi & 255, y0 = yi & 255;
            const int pX0 = p[x0], pX1 = p[x0 + 1];
            out[i] += eval_8corners(
                p, p[pX0 + y0], p[pX0 + y0 + 1], p[pX1 + y0], p[pX1 + y0 + 1],
                zi & 255, xf, yf, zf, smoothstep_d(xf), smoothstep_d(yf), smoothstep_d(zf)) * scale;
        }
    }
}

// ---- 4. Blended noise ----

static CHUNKING_FORCEINLINE void eval_blended_octave_scalar(
    const BlendedOctaveDesc* od, double xIn, double zIn, const int32_t* by,
    double* acc, int32_t start, int32_t end, int32_t maskMode, const double* mainBuf
) {
    const double yFactor = od->yFactor;
    const double smearYScale = od->smearYScale;
    const double invSmearYScale = od->invSmearYScale;
    const double invWeight = od->invWeight;
    const double yo = od->yo;
    const uint8_t* p = od->perm;
    const ColumnXZ xz = prepare_column_xz(p, xIn * od->xzScale, zIn * od->xzScale, od->xo, od->zo);
    const bool hasSmear = (smearYScale != 0.0);

    for (int32_t i = start; i < end; i++) {
        if (maskMode == 1 && !(mainBuf[i] < 1.0)) continue;
        if (maskMode == 2 && !(mainBuf[i] > 0.0)) continue;
        const double yScaled = (double)by[i] * yFactor;
        const double gy = wrap_coord(yScaled) + yo;
        const int32_t yi = fast_floor(gy);
        const double yf = gy - (double)yi;
        double weirdY = yf;
        if (hasSmear) {
            const double c = (yScaled >= 0.0 && yScaled < yf) ? yScaled : yf;
            weirdY = yf - __builtin_floor(c * invSmearYScale + SHIFT_UP_EPSILON) * smearYScale;
        }
        const int y0 = yi & 255;
        acc[i] += eval_8corners(
            p, p[xz.pX0 + y0], p[xz.pX0 + y0 + 1], p[xz.pX1 + y0], p[xz.pX1 + y0 + 1],
            xz.z0, xz.xf, weirdY, xz.zf, xz.u, smoothstep_d(yf), xz.w) * invWeight;
    }
}

CHUNKING_EXPORT void chunking_avx2_blended_col(
    const BlendedOctaveDesc* octs,
    int32_t numMain, int32_t numMin, int32_t numMax,
    double dx, double dz, double fx, double fz,
    const int32_t* by, int32_t startIdx, double* out, int32_t totalCount
) {
    if (startIdx < 0) startIdx = 0;
    int32_t rem = totalCount - startIdx;
    if (rem <= 0) return;

    const BlendedOctaveDesc* mainOcts = octs;
    const BlendedOctaveDesc* minOcts = octs + numMain;
    const BlendedOctaveDesc* maxOcts = minOcts + numMin;

    static constexpr int32_t TILE_SIZE = 128;
    alignas(32) double mainBuf[TILE_SIZE];
    alignas(32) double minBuf[TILE_SIZE];
    alignas(32) double maxBuf[TILE_SIZE];

    int32_t baseOff = startIdx;
    while (rem > 0) {
        const int32_t tile = (rem > TILE_SIZE) ? TILE_SIZE : rem;
        const int32_t* byTile = by + baseOff;
        double* outTile = out + baseOff;

        for (int32_t i = 0; i < tile; i++) mainBuf[i] = 0.0;
        for (int32_t o = 0; o < numMain; o++) {
            eval_blended_octave_scalar(mainOcts + o, fx, fz, byTile, mainBuf, 0, tile, 0, nullptr);
        }

        int32_t minFirst = tile, minLast = 0;
        int32_t maxFirst = tile, maxLast = 0;
        for (int32_t i = 0; i < tile; i++) {
            double b = (mainBuf[i] / 10.0 + 1.0) / 2.0;
            mainBuf[i] = b;
            if (b < 1.0) { if (i < minFirst) minFirst = i; minLast = i + 1; }
            if (b > 0.0) { if (i < maxFirst) maxFirst = i; maxLast = i + 1; }
        }

        const bool anyMin = (minFirst < minLast);
        const bool anyMax = (maxFirst < maxLast);

        if (anyMin) {
            for (int32_t i = minFirst; i < minLast; i++) minBuf[i] = 0.0;
            for (int32_t o = 0; o < numMin; o++) {
                eval_blended_octave_scalar(minOcts + o, dx, dz, byTile, minBuf, minFirst, minLast, anyMax ? 1 : 0, mainBuf);
            }
        }
        if (anyMax) {
            for (int32_t i = maxFirst; i < maxLast; i++) maxBuf[i] = 0.0;
            for (int32_t o = 0; o < numMax; o++) {
                eval_blended_octave_scalar(maxOcts + o, dx, dz, byTile, maxBuf, maxFirst, maxLast, anyMin ? 2 : 0, mainBuf);
            }
        }

        if (!anyMin && !anyMax) {
            for (int32_t i = 0; i < tile; i++) outTile[i] = mainBuf[i];
        } else if (!anyMin) {
            for (int32_t i = 0; i < tile; i++) outTile[i] = (maxBuf[i] / 512.0) / 128.0;
        } else if (!anyMax) {
            for (int32_t i = 0; i < tile; i++) outTile[i] = (minBuf[i] / 512.0) / 128.0;
        } else {
            for (int32_t i = 0; i < tile; i++) {
                const double b = mainBuf[i];
                if (!(b == b)) {
                    outTile[i] = b;
                    continue;
                }
                double clamped;
                if (b <= 0.0) clamped = minBuf[i] / 512.0;
                else if (b >= 1.0) clamped = maxBuf[i] / 512.0;
                else {
                    const double lo = minBuf[i] / 512.0;
                    clamped = lo + b * (maxBuf[i] / 512.0 - lo);
                }
                outTile[i] = clamped / 128.0;
            }
        }

        baseOff += tile;
        rem -= tile;
    }
}

// ---- 5. Biome R-tree search ----

static CHUNKING_FORCEINLINE int64_t axis_dist(int64_t t, int32_t lo, int32_t hi) {
    const int64_t l = (int64_t)lo, h = (int64_t)hi;
    if (t >= h) return t - h + 1;
    if (t < l) return l - t;
    return 0;
}

static CHUNKING_FORCEINLINE int64_t dist7_node_scalar(
    const FlatRTreeNode* node, int64_t t0, int64_t t1, int64_t t2, int64_t t3, int64_t t4, int64_t t5
) {
    const int64_t d0 = axis_dist(t0, node->lo[0], node->hi[0]);
    const int64_t d1 = axis_dist(t1, node->lo[1], node->hi[1]);
    const int64_t d2 = axis_dist(t2, node->lo[2], node->hi[2]);
    const int64_t d3 = axis_dist(t3, node->lo[3], node->hi[3]);
    const int64_t d4 = axis_dist(t4, node->lo[4], node->hi[4]);
    const int64_t d5 = axis_dist(t5, node->lo[5], node->hi[5]);
    return d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4 + d5 * d5 + node->offsetSq;
}

static CHUNKING_FORCEINLINE int64_t dist5_node_scalar(
    const FlatRTreeNode* node, int64_t t0, int64_t t1, int64_t t2, int64_t t3, int64_t t5
) {
    const int64_t d0 = axis_dist(t0, node->lo[0], node->hi[0]);
    const int64_t d1 = axis_dist(t1, node->lo[1], node->hi[1]);
    const int64_t d2 = axis_dist(t2, node->lo[2], node->hi[2]);
    const int64_t d3 = axis_dist(t3, node->lo[3], node->hi[3]);
    const int64_t d5 = axis_dist(t5, node->lo[5], node->hi[5]);
    return d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d5 * d5 + node->offsetSq;
}

static CHUNKING_FORCEINLINE bool is_depth_band_winner(
    const int64_t* bMins, const int64_t* bMaxs, int32_t len,
    int64_t pMin, int64_t pMax, int64_t d, int64_t dist
) {
    if (bMins == nullptr || bMaxs == nullptr || len <= 0) return false;
    for (int32_t i = 0; i < len; i++) {
        if (bMins[i] == pMin && bMaxs[i] == pMax) {
            if (i > 0) {
                int64_t gapLo = d - bMaxs[i - 1] + 1;
                if (gapLo <= 0 || (gapLo <= 3000000000LL && gapLo * gapLo <= dist)) return false;
            }
            if (i + 1 < len) {
                int64_t gapHi = bMins[i + 1] - d;
                if (gapHi <= 0 || (gapHi <= 3000000000LL && gapHi * gapHi <= dist)) return false;
            }
            return true;
        }
    }
    return false;
}

static constexpr int32_t RTREE_DFS_STACK_CAP = 256;

CHUNKING_EXPORT int32_t chunking_avx2_rtree_search_column(
    const FlatRTreeNode* nodes,
    int32_t nodeCount,
    int32_t seedLeafIdx,
    int32_t allDepthNonNeg,
    int32_t disjointDepthBands,
    const int64_t* depthBandMins,
    const int64_t* depthBandMaxs,
    int32_t bandCount,
    int32_t t0, int32_t t1, int32_t t2, int32_t t3, int32_t t5,
    const int32_t* depths,
    int32_t* outLeafIdx,
    int32_t count
) {
    if (count <= 0) return -1;
    if (nodeCount <= 0) {
        for (int32_t yi = 0; yi < count; yi++) outLeafIdx[yi] = -1;
        return -1;
    }
    if (nodes[0].childStart < 0) {
        for (int32_t yi = 0; yi < count; yi++) outLeafIdx[yi] = 0;
        return 0;
    }

    int32_t curLeafIdx = (seedLeafIdx >= 0 && seedLeafIdx < nodeCount && nodes[seedLeafIdx].childStart < 0)
        ? seedLeafIdx : -1;
    int64_t curLeafDMin = 0, curLeafDMax = 0, curLeafBaseDist = 0;
    if (curLeafIdx >= 0) {
        const FlatRTreeNode* leaf = nodes + curLeafIdx;
        curLeafDMin = (int64_t)leaf->lo[4];
        curLeafDMax = (int64_t)leaf->hi[4];
        curLeafBaseDist = dist5_node_scalar(leaf, t0, t1, t2, t3, t5);
    }

    const int32_t rootStart = nodes[0].childStart;
    const int32_t rootEnd = nodes[0].childEnd;
    if (rootStart < 0 || rootEnd > nodeCount || rootStart >= rootEnd) return INT32_MIN;

    int32_t dfsCur[RTREE_DFS_STACK_CAP];
    int32_t dfsEnd[RTREE_DFS_STACK_CAP];
    int64_t prevD = INT64_MIN;
    bool hasPrev = false;

    for (int32_t yi = 0; yi < count; yi++) {
        const int64_t d = (int64_t)depths[yi];
        if (hasPrev && d == prevD) {
            outLeafIdx[yi] = curLeafIdx;
            continue;
        }

        int64_t minDist = INT64_MAX;
        if (curLeafIdx >= 0) {
            if (hasPrev && allDepthNonNeg && prevD <= 0 && d <= prevD && curLeafDMin == 0) {
                prevD = d;
                outLeafIdx[yi] = curLeafIdx;
                continue;
            }
            const int64_t dd = d >= curLeafDMax ? (d - curLeafDMax + 1) : (d < curLeafDMin ? (curLeafDMin - d) : 0);
            const int64_t dist = curLeafBaseDist + dd * dd;
            if (dist == 0) {
                prevD = d;
                hasPrev = true;
                outLeafIdx[yi] = curLeafIdx;
                continue;
            }
            if (hasPrev && disjointDepthBands
                    && prevD >= curLeafDMin && prevD <= curLeafDMax
                    && d >= curLeafDMin && d <= curLeafDMax
                    && is_depth_band_winner(
                        depthBandMins, depthBandMaxs, bandCount, curLeafDMin, curLeafDMax, d, dist)) {
                prevD = d;
                outLeafIdx[yi] = curLeafIdx;
                continue;
            }
            minDist = dist;
        }

        int32_t bestIdx = -1;
        int32_t sp = 0;
        dfsCur[0] = rootStart;
        dfsEnd[0] = rootEnd;
        while (sp >= 0) {
            int32_t idx = dfsCur[sp];
            if (idx >= dfsEnd[sp]) {
                sp--;
                continue;
            }
            dfsCur[sp] = idx + 1;
            const FlatRTreeNode* node = nodes + idx;
            const int64_t cd = dist7_node_scalar(node, t0, t1, t2, t3, d, t5);
            if (minDist > cd) {
                const int32_t cs = node->childStart;
                if (cs < 0) {
                    bestIdx = idx;
                    if (cd == 0) break;
                    minDist = cd;
                } else {
                    if (sp + 1 >= RTREE_DFS_STACK_CAP) return INT32_MIN;
                    sp++;
                    dfsCur[sp] = cs;
                    dfsEnd[sp] = node->childEnd;
                }
            }
        }

        if (bestIdx >= 0) {
            curLeafIdx = bestIdx;
            const FlatRTreeNode* leaf = nodes + bestIdx;
            curLeafDMin = (int64_t)leaf->lo[4];
            curLeafDMax = (int64_t)leaf->hi[4];
            curLeafBaseDist = dist5_node_scalar(leaf, t0, t1, t2, t3, t5);
        }
        prevD = d;
        hasPrev = true;
        outLeafIdx[yi] = curLeafIdx;
    }
    return curLeafIdx;
}


// ---- 7. MC 26.3 Float32 DensityBuffer Perlin / SmearedPerlin volume kernel ----
#if defined(__ARM_NEON) || defined(__aarch64__)
static CHUNKING_FORCEINLINE float32x4_t lerp_f32x4(float32x4_t t, float32x4_t a, float32x4_t b) {
    return vaddq_f32(a, vmulq_f32(t, vsubq_f32(b, a)));
}
#endif

static CHUNKING_FORCEINLINE float lerp_f32(float t, float a, float b) {
    return a + t * (b - a);
}

static CHUNKING_FORCEINLINE float lerp3_f32(
    float sx, float sy, float sz,
    float v000, float v100, float v010, float v110,
    float v001, float v101, float v011, float v111
) {
    float a0 = lerp_f32(sx, v000, v100);
    float a1 = lerp_f32(sx, v010, v110);
    float b0 = lerp_f32(sx, v001, v101);
    float b1 = lerp_f32(sx, v011, v111);
    return lerp_f32(sz, lerp_f32(sy, a0, a1), lerp_f32(sy, b0, b1));
}

CHUNKING_EXPORT void chunking_avx2_perlin_volume_f32(
    const uint8_t* perm,
    const int32_t* xGrid,
    const float* fxArr,
    const float* sxArr,
    const int32_t* yGrid,
    const float* fyArr,
    const float* syArr,
    const int32_t* zGrid,
    const float* fzArr,
    const float* szArr,
    int32_t sizeX,
    int32_t sizeY,
    int32_t sizeZ,
    float factor,
    float* out
) {
    static const float GX_F[16] = { 1, -1, 1, -1, 1, -1, 1, -1, 0,  0,  0,  0, 1,  0, -1,  0 };
    static const float GY_F[16] = { 1,  1,-1, -1, 0,  0, 0,  0, 1, -1,  1, -1, 1, -1,  1, -1 };
    static const float GZ_F[16] = { 0,  0, 0,  0, 1,  1,-1, -1, 1,  1, -1, -1, 0,  1,  0, -1 };

    if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;

    uint8_t p[512];
#if defined(__ARM_NEON) || defined(__aarch64__)
    for (int i = 0; i < 256; i += 16) {
        const uint8x16_t vp = vld1q_u8(perm + i);
        vst1q_u8(p + i, vp);
        vst1q_u8(p + i + 256, vp);
    }

    const float32x4_t vOne = vdupq_n_f32(1.0f);
    const float32x4_t vFactor = vdupq_n_f32(factor);
#else
    for (int i = 0; i < 256; i++) {
        uint8_t v = perm[i];
        p[i] = v;
        p[i + 256] = v;
    }
#endif

    int32_t idx = 0;
    for (int32_t xi = 0; xi < sizeX; xi++) {
        const int32_t ix = xGrid[xi] & 255;
        const float fx = fxArr[xi];
        const float fx1 = fx - 1.0f;
        const float sx = sxArr[xi];
        const int32_t px0 = (int32_t)p[ix];
        const int32_t px1 = (int32_t)p[ix + 1];
#if defined(__ARM_NEON) || defined(__aarch64__)
        const float32x4_t vSx = vdupq_n_f32(sx);
#endif

        for (int32_t zi = 0; zi < sizeZ; zi++) {
            const int32_t iz = zGrid[zi] & 255;
            const int32_t iz1 = (iz + 1) & 255;
            const float fz = fzArr[zi];
            const float fz1 = fz - 1.0f;
            const float sz = szArr[zi];
#if defined(__ARM_NEON) || defined(__aarch64__)
            const float32x4_t vSz = vdupq_n_f32(sz);
#endif

            int32_t lastY = INT32_MIN;
            float d000 = 0.0f, d100 = 0.0f, d010 = 0.0f, d110 = 0.0f;
            float d001 = 0.0f, d101 = 0.0f, d011 = 0.0f, d111 = 0.0f;
            float gy000 = 0.0f, gy100 = 0.0f, gy010 = 0.0f, gy110 = 0.0f;
            float gy001 = 0.0f, gy101 = 0.0f, gy011 = 0.0f, gy111 = 0.0f;

            int32_t yi = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
            float32x4_t vd000 = vdupq_n_f32(0.0f), vd100 = vdupq_n_f32(0.0f);
            float32x4_t vd010 = vdupq_n_f32(0.0f), vd110 = vdupq_n_f32(0.0f);
            float32x4_t vd001 = vdupq_n_f32(0.0f), vd101 = vdupq_n_f32(0.0f);
            float32x4_t vd011 = vdupq_n_f32(0.0f), vd111 = vdupq_n_f32(0.0f);
            float32x4_t vgy000 = vdupq_n_f32(0.0f), vgy100 = vdupq_n_f32(0.0f);
            float32x4_t vgy010 = vdupq_n_f32(0.0f), vgy110 = vdupq_n_f32(0.0f);
            float32x4_t vgy001 = vdupq_n_f32(0.0f), vgy101 = vdupq_n_f32(0.0f);
            float32x4_t vgy011 = vdupq_n_f32(0.0f), vgy111 = vdupq_n_f32(0.0f);
            bool vecValid = false;

            while (yi + 4 <= sizeY) {
                const int32_t iy0 = yGrid[yi];
                if (iy0 == yGrid[yi + 3] && iy0 == yGrid[yi + 1] && iy0 == yGrid[yi + 2]) {
                    if (iy0 != lastY) {
                        lastY = iy0;
                        const int32_t py00 = (int32_t)p[(px0 + iy0) & 255];
                        const int32_t py01 = (int32_t)p[(px0 + iy0 + 1) & 255];
                        const int32_t py10 = (int32_t)p[(px1 + iy0) & 255];
                        const int32_t py11 = (int32_t)p[(px1 + iy0 + 1) & 255];

                        const int32_t g000 = p[py00 + iz] & 15;
                        const int32_t g100 = p[py10 + iz] & 15;
                        const int32_t g010 = p[py01 + iz] & 15;
                        const int32_t g110 = p[py11 + iz] & 15;
                        const int32_t g001 = p[py00 + iz1] & 15;
                        const int32_t g101 = p[py10 + iz1] & 15;
                        const int32_t g011 = p[py01 + iz1] & 15;
                        const int32_t g111 = p[py11 + iz1] & 15;

                        d000 = GX_F[g000] * fx  + GZ_F[g000] * fz;  gy000 = GY_F[g000];
                        d100 = GX_F[g100] * fx1 + GZ_F[g100] * fz;  gy100 = GY_F[g100];
                        d010 = GX_F[g010] * fx  + GZ_F[g010] * fz;  gy010 = GY_F[g010];
                        d110 = GX_F[g110] * fx1 + GZ_F[g110] * fz;  gy110 = GY_F[g110];
                        d001 = GX_F[g001] * fx  + GZ_F[g001] * fz1; gy001 = GY_F[g001];
                        d101 = GX_F[g101] * fx1 + GZ_F[g101] * fz1; gy101 = GY_F[g101];
                        d011 = GX_F[g011] * fx  + GZ_F[g011] * fz1; gy011 = GY_F[g011];
                        d111 = GX_F[g111] * fx1 + GZ_F[g111] * fz1; gy111 = GY_F[g111];
                        vecValid = false;
                    }
                    if (!vecValid) {
                        vd000 = vdupq_n_f32(d000); vgy000 = vdupq_n_f32(gy000);
                        vd100 = vdupq_n_f32(d100); vgy100 = vdupq_n_f32(gy100);
                        vd010 = vdupq_n_f32(d010); vgy010 = vdupq_n_f32(gy010);
                        vd110 = vdupq_n_f32(d110); vgy110 = vdupq_n_f32(gy110);
                        vd001 = vdupq_n_f32(d001); vgy001 = vdupq_n_f32(gy001);
                        vd101 = vdupq_n_f32(d101); vgy101 = vdupq_n_f32(gy101);
                        vd011 = vdupq_n_f32(d011); vgy011 = vdupq_n_f32(gy011);
                        vd111 = vdupq_n_f32(d111); vgy111 = vdupq_n_f32(gy111);
                        vecValid = true;
                    }
                    const float32x4_t vFy  = vld1q_f32(fyArr + yi);
                    const float32x4_t vFy1 = vsubq_f32(vFy, vOne);
                    const float32x4_t vSy  = vld1q_f32(syArr + yi);

                    const float32x4_t v000 = vaddq_f32(vd000, vmulq_f32(vgy000, vFy));
                    const float32x4_t v100 = vaddq_f32(vd100, vmulq_f32(vgy100, vFy));
                    const float32x4_t v010 = vaddq_f32(vd010, vmulq_f32(vgy010, vFy1));
                    const float32x4_t v110 = vaddq_f32(vd110, vmulq_f32(vgy110, vFy1));
                    const float32x4_t v001 = vaddq_f32(vd001, vmulq_f32(vgy001, vFy));
                    const float32x4_t v101 = vaddq_f32(vd101, vmulq_f32(vgy101, vFy));
                    const float32x4_t v011 = vaddq_f32(vd011, vmulq_f32(vgy011, vFy1));
                    const float32x4_t v111 = vaddq_f32(vd111, vmulq_f32(vgy111, vFy1));

                    const float32x4_t a0 = lerp_f32x4(vSx, v000, v100);
                    const float32x4_t a1 = lerp_f32x4(vSx, v010, v110);
                    const float32x4_t b0 = lerp_f32x4(vSx, v001, v101);
                    const float32x4_t b1 = lerp_f32x4(vSx, v011, v111);
                    const float32x4_t v  = lerp_f32x4(vSz, lerp_f32x4(vSy, a0, a1), lerp_f32x4(vSy, b0, b1));

                    const float32x4_t cur = vld1q_f32(out + idx);
                    vst1q_f32(out + idx, vaddq_f32(cur, vmulq_f32(vFactor, v)));
                    idx += 4;
                    yi += 4;
                } else {
                    alignas(16) float ad000[4], ad100[4], ad010[4], ad110[4];
                    alignas(16) float ad001[4], ad101[4], ad011[4], ad111[4];
                    alignas(16) float agy000[4], agy100[4], agy010[4], agy110[4];
                    alignas(16) float agy001[4], agy101[4], agy011[4], agy111[4];

                    for (int32_t k = 0; k < 4; k++) {
                        const int32_t iy = yGrid[yi + k];
                        if (iy != lastY) {
                            lastY = iy;
                            const int32_t py00 = (int32_t)p[(px0 + iy) & 255];
                            const int32_t py01 = (int32_t)p[(px0 + iy + 1) & 255];
                            const int32_t py10 = (int32_t)p[(px1 + iy) & 255];
                            const int32_t py11 = (int32_t)p[(px1 + iy + 1) & 255];

                            const int32_t g000 = p[py00 + iz] & 15;
                            const int32_t g100 = p[py10 + iz] & 15;
                            const int32_t g010 = p[py01 + iz] & 15;
                            const int32_t g110 = p[py11 + iz] & 15;
                            const int32_t g001 = p[py00 + iz1] & 15;
                            const int32_t g101 = p[py10 + iz1] & 15;
                            const int32_t g011 = p[py01 + iz1] & 15;
                            const int32_t g111 = p[py11 + iz1] & 15;

                            d000 = GX_F[g000] * fx  + GZ_F[g000] * fz;  gy000 = GY_F[g000];
                            d100 = GX_F[g100] * fx1 + GZ_F[g100] * fz;  gy100 = GY_F[g100];
                            d010 = GX_F[g010] * fx  + GZ_F[g010] * fz;  gy010 = GY_F[g010];
                            d110 = GX_F[g110] * fx1 + GZ_F[g110] * fz;  gy110 = GY_F[g110];
                            d001 = GX_F[g001] * fx  + GZ_F[g001] * fz1; gy001 = GY_F[g001];
                            d101 = GX_F[g101] * fx1 + GZ_F[g101] * fz1; gy101 = GY_F[g101];
                            d011 = GX_F[g011] * fx  + GZ_F[g011] * fz1; gy011 = GY_F[g011];
                            d111 = GX_F[g111] * fx1 + GZ_F[g111] * fz1; gy111 = GY_F[g111];
                            vecValid = false;
                        }
                        ad000[k] = d000; agy000[k] = gy000;
                        ad100[k] = d100; agy100[k] = gy100;
                        ad010[k] = d010; agy010[k] = gy010;
                        ad110[k] = d110; agy110[k] = gy110;
                        ad001[k] = d001; agy001[k] = gy001;
                        ad101[k] = d101; agy101[k] = gy101;
                        ad011[k] = d011; agy011[k] = gy011;
                        ad111[k] = d111; agy111[k] = gy111;
                    }

                    const float32x4_t vFy  = vld1q_f32(fyArr + yi);
                    const float32x4_t vFy1 = vsubq_f32(vFy, vOne);
                    const float32x4_t vSy  = vld1q_f32(syArr + yi);

                    const float32x4_t v000 = vaddq_f32(vld1q_f32(ad000), vmulq_f32(vld1q_f32(agy000), vFy));
                    const float32x4_t v100 = vaddq_f32(vld1q_f32(ad100), vmulq_f32(vld1q_f32(agy100), vFy));
                    const float32x4_t v010 = vaddq_f32(vld1q_f32(ad010), vmulq_f32(vld1q_f32(agy010), vFy1));
                    const float32x4_t v110 = vaddq_f32(vld1q_f32(ad110), vmulq_f32(vld1q_f32(agy110), vFy1));
                    const float32x4_t v001 = vaddq_f32(vld1q_f32(ad001), vmulq_f32(vld1q_f32(agy001), vFy));
                    const float32x4_t v101 = vaddq_f32(vld1q_f32(ad101), vmulq_f32(vld1q_f32(agy101), vFy));
                    const float32x4_t v011 = vaddq_f32(vld1q_f32(ad011), vmulq_f32(vld1q_f32(agy011), vFy1));
                    const float32x4_t v111 = vaddq_f32(vld1q_f32(ad111), vmulq_f32(vld1q_f32(agy111), vFy1));

                    const float32x4_t a0 = lerp_f32x4(vSx, v000, v100);
                    const float32x4_t a1 = lerp_f32x4(vSx, v010, v110);
                    const float32x4_t b0 = lerp_f32x4(vSx, v001, v101);
                    const float32x4_t b1 = lerp_f32x4(vSx, v011, v111);
                    const float32x4_t v  = lerp_f32x4(vSz, lerp_f32x4(vSy, a0, a1), lerp_f32x4(vSy, b0, b1));

                    const float32x4_t cur = vld1q_f32(out + idx);
                    vst1q_f32(out + idx, vaddq_f32(cur, vmulq_f32(vFactor, v)));
                    idx += 4;
                    yi += 4;
                }
            }
#endif
            for (; yi < sizeY; yi++) {
                const int32_t iy = yGrid[yi];
                if (iy != lastY) {
                    lastY = iy;
                    const int32_t py00 = (int32_t)p[(px0 + iy) & 255];
                    const int32_t py01 = (int32_t)p[(px0 + iy + 1) & 255];
                    const int32_t py10 = (int32_t)p[(px1 + iy) & 255];
                    const int32_t py11 = (int32_t)p[(px1 + iy + 1) & 255];

                    const int32_t g000 = p[py00 + iz] & 15;
                    const int32_t g100 = p[py10 + iz] & 15;
                    const int32_t g010 = p[py01 + iz] & 15;
                    const int32_t g110 = p[py11 + iz] & 15;
                    const int32_t g001 = p[py00 + iz1] & 15;
                    const int32_t g101 = p[py10 + iz1] & 15;
                    const int32_t g011 = p[py01 + iz1] & 15;
                    const int32_t g111 = p[py11 + iz1] & 15;

                    d000 = GX_F[g000] * fx  + GZ_F[g000] * fz;  gy000 = GY_F[g000];
                    d100 = GX_F[g100] * fx1 + GZ_F[g100] * fz;  gy100 = GY_F[g100];
                    d010 = GX_F[g010] * fx  + GZ_F[g010] * fz;  gy010 = GY_F[g010];
                    d110 = GX_F[g110] * fx1 + GZ_F[g110] * fz;  gy110 = GY_F[g110];
                    d001 = GX_F[g001] * fx  + GZ_F[g001] * fz1; gy001 = GY_F[g001];
                    d101 = GX_F[g101] * fx1 + GZ_F[g101] * fz1; gy101 = GY_F[g101];
                    d011 = GX_F[g011] * fx  + GZ_F[g011] * fz1; gy011 = GY_F[g011];
                    d111 = GX_F[g111] * fx1 + GZ_F[g111] * fz1; gy111 = GY_F[g111];
                }
                const float fy = fyArr[yi];
                const float fy1 = fy - 1.0f;
                const float sy = syArr[yi];
                const float v = lerp3_f32(
                    sx, sy, sz,
                    d000 + gy000 * fy,  d100 + gy100 * fy,
                    d010 + gy010 * fy1, d110 + gy110 * fy1,
                    d001 + gy001 * fy,  d101 + gy101 * fy,
                    d011 + gy011 * fy1, d111 + gy111 * fy1
                );
                out[idx++] += factor * v;
            }
        }
    }
}

} // extern "C"
