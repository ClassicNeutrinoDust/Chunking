#include <immintrin.h>
#include <math.h>
#include <stdint.h>

#ifdef _MSC_VER
#include <intrin.h>
#pragma fp_contract(off)
#pragma float_control(precise, on)
#define CHUNKING_FORCEINLINE __forceinline
#define CHUNKING_EXPORT __declspec(dllexport)
#else
#define CHUNKING_FORCEINLINE __attribute__((always_inline)) inline
#define CHUNKING_EXPORT __attribute__((visibility("default")))
#endif

extern "C" {

// ---- 1. CPU feature check ----

// Scalar CPUID + OSXSAVE guard so non-AVX2 CPUs fall back to Java without SIGILL.
#ifndef _MSC_VER
__attribute__((target("no-avx,no-avx2")))
#endif
CHUNKING_EXPORT int32_t chunking_avx2_cpu_supported() {
#ifdef _MSC_VER
    int info[4] = {0, 0, 0, 0};
    __cpuid(info, 0);
    if (info[0] < 7) return 0;
    __cpuid(info, 1);
    if ((info[2] & (1 << 27)) == 0 || (info[2] & (1 << 28)) == 0) return 0;
    if ((_xgetbv(0) & 0x6ULL) != 0x6ULL) return 0;
    __cpuidex(info, 7, 0);
    return (info[1] & (1 << 5)) != 0 ? 1 : 0;
#else
    uint32_t eax = 0, ebx = 0, ecx = 0, edx = 0;
    __asm__ __volatile__("cpuid" : "=a"(eax), "=b"(ebx), "=c"(ecx), "=d"(edx) : "a"(0), "c"(0));
    if (eax < 7u) return 0;
    __asm__ __volatile__("cpuid" : "=a"(eax), "=b"(ebx), "=c"(ecx), "=d"(edx) : "a"(1), "c"(0));
    if ((ecx & (1u << 27)) == 0 || (ecx & (1u << 28)) == 0) return 0;
    uint32_t xcr0Lo = 0, xcr0Hi = 0;
    __asm__ __volatile__(".byte 0x0f, 0x01, 0xd0" : "=a"(xcr0Lo), "=d"(xcr0Hi) : "c"(0));
    if ((xcr0Lo & 0x6u) != 0x6u) return 0;
    __asm__ __volatile__("cpuid" : "=a"(eax), "=b"(ebx), "=c"(ecx), "=d"(edx) : "a"(7), "c"(0));
    return (ebx & (1u << 5)) != 0 ? 1 : 0;
#endif
}

// ---- 2. Shared ABI structs & math helpers ----

// Must match NativeAvx2 octave layout (576 bytes, 32-byte aligned).
struct alignas(32) OctaveDesc {
    double factor;
    double scale;
    double xo;
    double yo;
    double zo;
    double _pad;
    uint8_t perm[512];
};

// Must match NativeAvx2 blended octave layout (576 bytes, 32-byte aligned).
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

static_assert(sizeof(OctaveDesc) == 576, "OctaveDesc must be 576 bytes");
static_assert(sizeof(BlendedOctaveDesc) == 576, "BlendedOctaveDesc must be 576 bytes");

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
    return v - floor(v / 3.3554432E7 + 0.5) * 3.3554432E7;
}

static CHUNKING_FORCEINLINE __m256d wrap_coord4(__m256d v) {
    const __m256d limLo = _mm256_set1_pd(-1.6777215E7);
    const __m256d limHi = _mm256_set1_pd(1.6777215E7);
    __m256d ok = _mm256_and_pd(
        _mm256_cmp_pd(v, limLo, _CMP_GT_OQ),
        _mm256_cmp_pd(v, limHi, _CMP_LT_OQ));
    if (_mm256_movemask_pd(ok) == 0xF) return v;

    const __m256d period = _mm256_set1_pd(3.3554432E7);
    const __m256d invPeriod = _mm256_set1_pd(1.0 / 3.3554432E7);
    const __m256d half = _mm256_set1_pd(0.5);
    __m256d q = _mm256_floor_pd(_mm256_add_pd(_mm256_mul_pd(v, invPeriod), half));
    return _mm256_blendv_pd(_mm256_sub_pd(v, _mm256_mul_pd(q, period)), v, ok);
}

static CHUNKING_FORCEINLINE double smoothstep_d(double t) {
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

static CHUNKING_FORCEINLINE double lerp_d(double t, double a, double b) {
    return a + t * (b - a);
}

static CHUNKING_FORCEINLINE __m256d smoothstep4(__m256d t) {
    const __m256d c6 = _mm256_set1_pd(6.0);
    const __m256d c15 = _mm256_set1_pd(15.0);
    const __m256d c10 = _mm256_set1_pd(10.0);
    __m256d t2 = _mm256_mul_pd(t, t);
    __m256d t3 = _mm256_mul_pd(t2, t);
    __m256d inner = _mm256_sub_pd(_mm256_mul_pd(t, c6), c15);
    return _mm256_mul_pd(t3, _mm256_add_pd(_mm256_mul_pd(t, inner), c10));
}

static CHUNKING_FORCEINLINE __m256d lerp4(__m256d t, __m256d a, __m256d b) {
    return _mm256_add_pd(a, _mm256_mul_pd(t, _mm256_sub_pd(b, a)));
}

static CHUNKING_FORCEINLINE double grad_dot(int h, double x, double y, double z) {
    return (GX[h] * x + GY[h] * y) + GZ[h] * z;
}

// Branchless 4-lane gradient dot product avoiding stack stores and store-forwarding stalls.
static CHUNKING_FORCEINLINE __m256d grad_dot4_reg(
    int h0, int h1, int h2, int h3,
    __m256d x, __m256d y, __m256d z
) {
    const __m256i vh = _mm256_cvtepi32_epi64(_mm_set_epi32(h3, h2, h1, h0));
    const __m256i mUY   = _mm256_set1_epi64x((int64_t)0x00F5000000000000ULL);
    const __m256i mUNeg = _mm256_set1_epi64x((int64_t)0x5557000000000000ULL);
    const __m256i mVZ   = _mm256_set1_epi64x((int64_t)0x0FF5000000000000ULL);
    const __m256i mVNeg = _mm256_set1_epi64x((int64_t)0x3331000000000000ULL);
    const __m256d signBit = _mm256_castsi256_pd(_mm256_set1_epi64x((int64_t)0x8000000000000000ULL));

    __m256d u = _mm256_blendv_pd(x, y, _mm256_castsi256_pd(_mm256_sllv_epi64(mUY, vh)));
    u = _mm256_xor_pd(u, _mm256_and_pd(_mm256_castsi256_pd(_mm256_sllv_epi64(mUNeg, vh)), signBit));

    __m256d v = _mm256_blendv_pd(y, z, _mm256_castsi256_pd(_mm256_sllv_epi64(mVZ, vh)));
    v = _mm256_xor_pd(v, _mm256_and_pd(_mm256_castsi256_pd(_mm256_sllv_epi64(mVNeg, vh)), signBit));

    return _mm256_add_pd(u, v);
}

struct ColumnXZ {
    double xf, xf1, zf, zf1, u, w;
    int32_t p0, p1, iz0, iz1;
};

static CHUNKING_FORCEINLINE ColumnXZ prepare_column_xz(
    const uint8_t* perm, double xCoord, double zCoord, double xo, double zo
) {
    ColumnXZ c;
    double dx = wrap_coord(xCoord) + xo;
    double dz = wrap_coord(zCoord) + zo;
    int32_t ix = fast_floor(dx);
    int32_t iz = fast_floor(dz);
    c.xf = dx - (double)ix;
    c.zf = dz - (double)iz;
    c.xf1 = c.xf - 1.0;
    c.zf1 = c.zf - 1.0;
    c.u = smoothstep_d(c.xf);
    c.w = smoothstep_d(c.zf);
    int32_t ix0 = ix & 255;
    c.p0 = perm[ix0];
    c.p1 = perm[ix0 + 1];
    c.iz0 = iz & 255;
    c.iz1 = (iz + 1) & 255;
    return c;
}

struct YSlabCoeffs {
    double lc0, ls0, lc1, ls1;
    __m256d vlc0, vls0, vlc1, vls1;
};

// Precomputes linear Y coefficients (base + slope * yf) for a uniform Y lattice slab.
static CHUNKING_FORCEINLINE YSlabCoeffs compute_y_slab(
    const ColumnXZ& xz, const uint8_t* perm, int32_t iy
) {
    int32_t iy0 = iy & 255;
    int32_t k = perm[xz.p0 + iy0];
    int32_t l = perm[xz.p0 + iy0 + 1];
    int32_t m = perm[xz.p1 + iy0];
    int32_t n = perm[xz.p1 + iy0 + 1];

    int h000 = perm[k + xz.iz0] & 15, h100 = perm[m + xz.iz0] & 15;
    int h010 = perm[l + xz.iz0] & 15, h110 = perm[n + xz.iz0] & 15;
    int h001 = perm[k + xz.iz1] & 15, h101 = perm[m + xz.iz1] & 15;
    int h011 = perm[l + xz.iz1] & 15, h111 = perm[n + xz.iz1] & 15;

    double b000 = GX[h000] * xz.xf  + GZ[h000] * xz.zf,  s000 = GY[h000];
    double b100 = GX[h100] * xz.xf1 + GZ[h100] * xz.zf,  s100 = GY[h100];
    double s010 = GY[h010], b010 = GX[h010] * xz.xf  + GZ[h010] * xz.zf  - s010;
    double s110 = GY[h110], b110 = GX[h110] * xz.xf1 + GZ[h110] * xz.zf  - s110;
    double b001 = GX[h001] * xz.xf  + GZ[h001] * xz.zf1, s001 = GY[h001];
    double b101 = GX[h101] * xz.xf1 + GZ[h101] * xz.zf1, s101 = GY[h101];
    double s011 = GY[h011], b011 = GX[h011] * xz.xf  + GZ[h011] * xz.zf1 - s011;
    double s111 = GY[h111], b111 = GX[h111] * xz.xf1 + GZ[h111] * xz.zf1 - s111;

    YSlabCoeffs out;
    out.lc0 = lerp_d(xz.w, lerp_d(xz.u, b000, b100), lerp_d(xz.u, b001, b101));
    out.ls0 = lerp_d(xz.w, lerp_d(xz.u, s000, s100), lerp_d(xz.u, s001, s101));
    out.lc1 = lerp_d(xz.w, lerp_d(xz.u, b010, b110), lerp_d(xz.u, b011, b111));
    out.ls1 = lerp_d(xz.w, lerp_d(xz.u, s010, s110), lerp_d(xz.u, s011, s111));
    out.vlc0 = _mm256_set1_pd(out.lc0);
    out.vls0 = _mm256_set1_pd(out.ls0);
    out.vlc1 = _mm256_set1_pd(out.lc1);
    out.vls1 = _mm256_set1_pd(out.ls1);
    return out;
}

static CHUNKING_FORCEINLINE __m256d eval_8corners_avx2(
    const uint8_t* perm,
    int32_t k0, int32_t k1, int32_t k2, int32_t k3,
    int32_t l0, int32_t l1, int32_t l2, int32_t l3,
    int32_t m0, int32_t m1, int32_t m2, int32_t m3,
    int32_t n0, int32_t n1, int32_t n2, int32_t n3,
    int32_t iz0_0, int32_t iz0_1, int32_t iz0_2, int32_t iz0_3,
    int32_t iz1_0, int32_t iz1_1, int32_t iz1_2, int32_t iz1_3,
    __m256d xf, __m256d xf1, __m256d yf, __m256d yf1, __m256d zf, __m256d zf1,
    __m256d u, __m256d v, __m256d w
) {
    __m256d d000 = grad_dot4_reg(perm[k0 + iz0_0] & 15, perm[k1 + iz0_1] & 15, perm[k2 + iz0_2] & 15, perm[k3 + iz0_3] & 15, xf,  yf,  zf);
    __m256d d100 = grad_dot4_reg(perm[m0 + iz0_0] & 15, perm[m1 + iz0_1] & 15, perm[m2 + iz0_2] & 15, perm[m3 + iz0_3] & 15, xf1, yf,  zf);
    __m256d d010 = grad_dot4_reg(perm[l0 + iz0_0] & 15, perm[l1 + iz0_1] & 15, perm[l2 + iz0_2] & 15, perm[l3 + iz0_3] & 15, xf,  yf1, zf);
    __m256d d110 = grad_dot4_reg(perm[n0 + iz0_0] & 15, perm[n1 + iz0_1] & 15, perm[n2 + iz0_2] & 15, perm[n3 + iz0_3] & 15, xf1, yf1, zf);
    __m256d d001 = grad_dot4_reg(perm[k0 + iz1_0] & 15, perm[k1 + iz1_1] & 15, perm[k2 + iz1_2] & 15, perm[k3 + iz1_3] & 15, xf,  yf,  zf1);
    __m256d d101 = grad_dot4_reg(perm[m0 + iz1_0] & 15, perm[m1 + iz1_1] & 15, perm[m2 + iz1_2] & 15, perm[m3 + iz1_3] & 15, xf1, yf,  zf1);
    __m256d d011 = grad_dot4_reg(perm[l0 + iz1_0] & 15, perm[l1 + iz1_1] & 15, perm[l2 + iz1_2] & 15, perm[l3 + iz1_3] & 15, xf,  yf1, zf1);
    __m256d d111 = grad_dot4_reg(perm[n0 + iz1_0] & 15, perm[n1 + iz1_1] & 15, perm[n2 + iz1_2] & 15, perm[n3 + iz1_3] & 15, xf1, yf1, zf1);

    __m256d x00 = lerp4(u, d000, d100);
    __m256d x10 = lerp4(u, d010, d110);
    __m256d x01 = lerp4(u, d001, d101);
    __m256d x11 = lerp4(u, d011, d111);
    return lerp4(w, lerp4(v, x00, x10), lerp4(v, x01, x11));
}

static CHUNKING_FORCEINLINE double eval_8corners_scalar(
    const uint8_t* perm, int32_t k, int32_t l, int32_t m, int32_t n,
    int32_t iz0, int32_t iz1,
    double xf, double xf1, double yf, double yf1, double zf, double zf1,
    double u, double v, double w
) {
    double x00 = lerp_d(u, grad_dot(perm[k + iz0] & 15, xf, yf, zf),  grad_dot(perm[m + iz0] & 15, xf1, yf, zf));
    double x10 = lerp_d(u, grad_dot(perm[l + iz0] & 15, xf, yf1, zf), grad_dot(perm[n + iz0] & 15, xf1, yf1, zf));
    double x01 = lerp_d(u, grad_dot(perm[k + iz1] & 15, xf, yf, zf1), grad_dot(perm[m + iz1] & 15, xf1, yf, zf1));
    double x11 = lerp_d(u, grad_dot(perm[l + iz1] & 15, xf, yf1, zf1), grad_dot(perm[n + iz1] & 15, xf1, yf1, zf1));
    return lerp_d(w, lerp_d(v, x00, x10), lerp_d(v, x01, x11));
}

// ---- 3. Normal Perlin noise ----

CHUNKING_EXPORT void chunking_avx2_normal_col(
    const OctaveDesc* octs,
    int32_t numOctaves,
    double xFixed,
    const int32_t* by,
    int32_t startIdx,
    double yScale,
    double zFixed,
    double* out,
    int32_t totalCount
) {
    if (startIdx < 0) startIdx = 0;
    int32_t count = totalCount - startIdx;
    if (count <= 0) return;
    by += startIdx;
    out += startIdx;
    if (numOctaves <= 0) {
        for (int32_t i = 0; i < count; i++) out[i] = 0.0;
        return;
    }

    for (int32_t o = 0; o < numOctaves; o++) {
        const OctaveDesc* oct = octs + o;
        const double factor = oct->factor;
        const double scale = oct->scale;
        const double yo = oct->yo;
        const uint8_t* perm = oct->perm;
        const bool firstOct = (o == 0);

        ColumnXZ xz = prepare_column_xz(perm, xFixed * factor, zFixed * factor, oct->xo, oct->zo);
        double yFactor = yScale * factor;

        if (yFactor == 0.0) {
            int32_t iy = fast_floor(yo);
            double yf = yo - (double)iy;
            int32_t iy0 = iy & 255;
            double delta = eval_8corners_scalar(
                perm, perm[xz.p0 + iy0], perm[xz.p0 + iy0 + 1], perm[xz.p1 + iy0], perm[xz.p1 + iy0 + 1],
                xz.iz0, xz.iz1, xz.xf, xz.xf1, yf, yf - 1.0, xz.zf, xz.zf1, xz.u, smoothstep_d(yf), xz.w) * scale;
            if (firstOct) {
                for (int32_t i = 0; i < count; i++) out[i] = delta;
            } else {
                for (int32_t i = 0; i < count; i++) out[i] += delta;
            }
            continue;
        }

        __m256d vu = _mm256_set1_pd(xz.u), vw = _mm256_set1_pd(xz.w);
        __m256d vyFactor = _mm256_set1_pd(yFactor), vyo = _mm256_set1_pd(yo), vscale = _mm256_set1_pd(scale);
        __m256d vone = _mm256_set1_pd(1.0);
        __m256d vxf = _mm256_set1_pd(xz.xf), vxf1 = _mm256_set1_pd(xz.xf1);
        __m256d vzf = _mm256_set1_pd(xz.zf), vzf1 = _mm256_set1_pd(xz.zf1);

        int32_t prevIy = INT32_MIN;
        YSlabCoeffs slab{};

        int32_t i = 0;
        for (; i + 3 < count; i += 4) {
            __m128i by4 = _mm_loadu_si128((const __m128i*)(by + i));
            __m256d dy = _mm256_add_pd(wrap_coord4(_mm256_mul_pd(_mm256_cvtepi32_pd(by4), vyFactor)), vyo);
            __m256d vyFloor = _mm256_floor_pd(dy);
            __m256d vyf = _mm256_sub_pd(dy, vyFloor);
            __m128i iy4 = _mm256_cvttpd_epi32(vyFloor);

            int32_t iy0 = _mm_cvtsi128_si32(iy4);
            const bool uniformSlab = _mm_movemask_epi8(_mm_cmpeq_epi32(iy4, _mm_shuffle_epi32(iy4, 0))) == 0xFFFF;

            __m256d vv = smoothstep4(vyf);
            __m256d val;
            if (uniformSlab) {
                if (iy0 != prevIy) {
                    prevIy = iy0;
                    slab = compute_y_slab(xz, perm, iy0);
                }
                __m256d y0 = _mm256_add_pd(slab.vlc0, _mm256_mul_pd(slab.vls0, vyf));
                __m256d y1 = _mm256_add_pd(slab.vlc1, _mm256_mul_pd(slab.vls1, vyf));
                val = _mm256_mul_pd(lerp4(vv, y0, y1), vscale);
            } else {
                int32_t iy1 = _mm_extract_epi32(iy4, 1);
                int32_t iy2 = _mm_extract_epi32(iy4, 2);
                int32_t iy3 = _mm_extract_epi32(iy4, 3);
                __m256d vyf1 = _mm256_sub_pd(vyf, vone);
                int32_t a0 = iy0 & 255, a1 = iy1 & 255, a2 = iy2 & 255, a3 = iy3 & 255;
                __m256d res = eval_8corners_avx2(
                    perm,
                    perm[xz.p0 + a0], perm[xz.p0 + a1], perm[xz.p0 + a2], perm[xz.p0 + a3],
                    perm[xz.p0 + a0 + 1], perm[xz.p0 + a1 + 1], perm[xz.p0 + a2 + 1], perm[xz.p0 + a3 + 1],
                    perm[xz.p1 + a0], perm[xz.p1 + a1], perm[xz.p1 + a2], perm[xz.p1 + a3],
                    perm[xz.p1 + a0 + 1], perm[xz.p1 + a1 + 1], perm[xz.p1 + a2 + 1], perm[xz.p1 + a3 + 1],
                    xz.iz0, xz.iz0, xz.iz0, xz.iz0, xz.iz1, xz.iz1, xz.iz1, xz.iz1,
                    vxf, vxf1, vyf, vyf1, vzf, vzf1, vu, vv, vw);
                val = _mm256_mul_pd(res, vscale);
            }
            if (firstOct) {
                _mm256_storeu_pd(out + i, val);
            } else {
                _mm256_storeu_pd(out + i, _mm256_add_pd(_mm256_loadu_pd(out + i), val));
            }
        }

        for (; i < count; i++) {
            double dy = wrap_coord((double)by[i] * yFactor) + yo;
            int32_t iy = fast_floor(dy);
            double yf = dy - (double)iy;
            if (iy != prevIy) {
                prevIy = iy;
                slab = compute_y_slab(xz, perm, iy);
            }
            double val = lerp_d(smoothstep_d(yf), slab.lc0 + slab.ls0 * yf, slab.lc1 + slab.ls1 * yf) * scale;
            if (firstOct) out[i] = val;
            else out[i] += val;
        }
    }
}

CHUNKING_EXPORT void chunking_avx2_normal_batch3d_int(
    const OctaveDesc* octs,
    int32_t numOctaves,
    const int32_t* bx,
    const int32_t* by,
    const int32_t* bz,
    double xzScale,
    double yScale,
    double* out,
    int32_t count
) {
    if (count <= 0) return;
    if (numOctaves <= 0) {
        for (int32_t i = 0; i < count; i++) out[i] = 0.0;
        return;
    }

    const __m256d vone = _mm256_set1_pd(1.0);
    const __m256d vxzScale = _mm256_set1_pd(xzScale);
    const __m256d vyScale = _mm256_set1_pd(yScale);
    const bool zeroYScale = (yScale == 0.0);

    for (int32_t o = 0; o < numOctaves; o++) {
        const OctaveDesc* oct = octs + o;
        const double factor = oct->factor;
        const double scale = oct->scale;
        const double xo = oct->xo, yo = oct->yo, zo = oct->zo;
        const uint8_t* perm = oct->perm;
        const bool firstOct = (o == 0);

        const __m256d vxFactor = _mm256_mul_pd(vxzScale, _mm256_set1_pd(factor));
        const __m256d vxo = _mm256_set1_pd(xo), vzo = _mm256_set1_pd(zo);
        const __m256d vscale = _mm256_set1_pd(scale);
        const double xFactorS = xzScale * factor;

        if (zeroYScale) {
            const int32_t iyConst = fast_floor(yo);
            const int32_t iy0Const = iyConst & 255;
            const double yfConst = yo - (double)iyConst;
            const double yf1Const = yfConst - 1.0;
            const double vConst = smoothstep_d(yfConst);
            const __m256d vyfC = _mm256_set1_pd(yfConst);
            const __m256d vyf1C = _mm256_set1_pd(yf1Const);
            const __m256d vvC = _mm256_set1_pd(vConst);

            int32_t i = 0;
            for (; i + 3 < count; i += 4) {
                __m256d bxD = _mm256_cvtepi32_pd(_mm_loadu_si128((const __m128i*)(bx + i)));
                __m256d bzD = _mm256_cvtepi32_pd(_mm_loadu_si128((const __m128i*)(bz + i)));

                __m256d dx = _mm256_add_pd(wrap_coord4(_mm256_mul_pd(bxD, vxFactor)), vxo);
                __m256d dz = _mm256_add_pd(wrap_coord4(_mm256_mul_pd(bzD, vxFactor)), vzo);

                __m256d flX = _mm256_floor_pd(dx), flZ = _mm256_floor_pd(dz);
                __m256d xf = _mm256_sub_pd(dx, flX), zf = _mm256_sub_pd(dz, flZ);
                __m256d xf1 = _mm256_sub_pd(xf, vone), zf1 = _mm256_sub_pd(zf, vone);

                __m128i ix4 = _mm256_cvttpd_epi32(flX), iz4 = _mm256_cvttpd_epi32(flZ);
                int32_t ix0 = _mm_cvtsi128_si32(ix4) & 255, ix1 = _mm_extract_epi32(ix4, 1) & 255;
                int32_t ix2 = _mm_extract_epi32(ix4, 2) & 255, ix3 = _mm_extract_epi32(ix4, 3) & 255;
                int32_t iz0_0 = _mm_cvtsi128_si32(iz4) & 255,    iz1_0 = (iz0_0 + 1) & 255;
                int32_t iz0_1 = _mm_extract_epi32(iz4, 1) & 255, iz1_1 = (iz0_1 + 1) & 255;
                int32_t iz0_2 = _mm_extract_epi32(iz4, 2) & 255, iz1_2 = (iz0_2 + 1) & 255;
                int32_t iz0_3 = _mm_extract_epi32(iz4, 3) & 255, iz1_3 = (iz0_3 + 1) & 255;

                int32_t p0_0 = perm[ix0], p1_0 = perm[ix0 + 1];
                int32_t p0_1 = perm[ix1], p1_1 = perm[ix1 + 1];
                int32_t p0_2 = perm[ix2], p1_2 = perm[ix2 + 1];
                int32_t p0_3 = perm[ix3], p1_3 = perm[ix3 + 1];

                __m256d res = eval_8corners_avx2(
                    perm,
                    perm[p0_0 + iy0Const], perm[p0_1 + iy0Const], perm[p0_2 + iy0Const], perm[p0_3 + iy0Const],
                    perm[p0_0 + iy0Const + 1], perm[p0_1 + iy0Const + 1], perm[p0_2 + iy0Const + 1], perm[p0_3 + iy0Const + 1],
                    perm[p1_0 + iy0Const], perm[p1_1 + iy0Const], perm[p1_2 + iy0Const], perm[p1_3 + iy0Const],
                    perm[p1_0 + iy0Const + 1], perm[p1_1 + iy0Const + 1], perm[p1_2 + iy0Const + 1], perm[p1_3 + iy0Const + 1],
                    iz0_0, iz0_1, iz0_2, iz0_3, iz1_0, iz1_1, iz1_2, iz1_3,
                    xf, xf1, vyfC, vyf1C, zf, zf1, smoothstep4(xf), vvC, smoothstep4(zf));
                __m256d val = _mm256_mul_pd(res, vscale);
                if (firstOct) {
                    _mm256_storeu_pd(out + i, val);
                } else {
                    _mm256_storeu_pd(out + i, _mm256_add_pd(_mm256_loadu_pd(out + i), val));
                }
            }

            for (; i < count; i++) {
                double dx = wrap_coord((double)bx[i] * xFactorS) + xo;
                double dz = wrap_coord((double)bz[i] * xFactorS) + zo;
                int32_t ix = fast_floor(dx), iz = fast_floor(dz);
                double xf = dx - (double)ix, zf = dz - (double)iz;
                int32_t ix0 = ix & 255, iz0 = iz & 255;
                int32_t p0 = perm[ix0], p1 = perm[ix0 + 1];
                double val = eval_8corners_scalar(
                    perm, perm[p0 + iy0Const], perm[p0 + iy0Const + 1], perm[p1 + iy0Const], perm[p1 + iy0Const + 1],
                    iz0, (iz0 + 1) & 255, xf, xf - 1.0, yfConst, yf1Const, zf, zf - 1.0,
                    smoothstep_d(xf), vConst, smoothstep_d(zf)) * scale;
                if (firstOct) out[i] = val;
                else out[i] += val;
            }
            continue;
        }

        const __m256d vyFactor = _mm256_mul_pd(vyScale, _mm256_set1_pd(factor));
        const __m256d vyo = _mm256_set1_pd(yo);
        const double yFactorS = yScale * factor;

        int32_t i = 0;
        for (; i + 3 < count; i += 4) {
            __m256d bxD = _mm256_cvtepi32_pd(_mm_loadu_si128((const __m128i*)(bx + i)));
            __m256d byD = _mm256_cvtepi32_pd(_mm_loadu_si128((const __m128i*)(by + i)));
            __m256d bzD = _mm256_cvtepi32_pd(_mm_loadu_si128((const __m128i*)(bz + i)));

            __m256d dx = _mm256_add_pd(wrap_coord4(_mm256_mul_pd(bxD, vxFactor)), vxo);
            __m256d dy = _mm256_add_pd(wrap_coord4(_mm256_mul_pd(byD, vyFactor)), vyo);
            __m256d dz = _mm256_add_pd(wrap_coord4(_mm256_mul_pd(bzD, vxFactor)), vzo);

            __m256d flX = _mm256_floor_pd(dx), flY = _mm256_floor_pd(dy), flZ = _mm256_floor_pd(dz);
            __m256d xf = _mm256_sub_pd(dx, flX), yf = _mm256_sub_pd(dy, flY), zf = _mm256_sub_pd(dz, flZ);
            __m256d xf1 = _mm256_sub_pd(xf, vone), yf1 = _mm256_sub_pd(yf, vone), zf1 = _mm256_sub_pd(zf, vone);

            __m128i ix4 = _mm256_cvttpd_epi32(flX), iy4 = _mm256_cvttpd_epi32(flY), iz4 = _mm256_cvttpd_epi32(flZ);
            int32_t ix0 = _mm_cvtsi128_si32(ix4) & 255, ix1 = _mm_extract_epi32(ix4, 1) & 255;
            int32_t ix2 = _mm_extract_epi32(ix4, 2) & 255, ix3 = _mm_extract_epi32(ix4, 3) & 255;
            int32_t iy0 = _mm_cvtsi128_si32(iy4) & 255, iy1 = _mm_extract_epi32(iy4, 1) & 255;
            int32_t iy2 = _mm_extract_epi32(iy4, 2) & 255, iy3 = _mm_extract_epi32(iy4, 3) & 255;
            int32_t iz0_0 = _mm_cvtsi128_si32(iz4) & 255,    iz1_0 = (iz0_0 + 1) & 255;
            int32_t iz0_1 = _mm_extract_epi32(iz4, 1) & 255, iz1_1 = (iz0_1 + 1) & 255;
            int32_t iz0_2 = _mm_extract_epi32(iz4, 2) & 255, iz1_2 = (iz0_2 + 1) & 255;
            int32_t iz0_3 = _mm_extract_epi32(iz4, 3) & 255, iz1_3 = (iz0_3 + 1) & 255;

            int32_t p0_0 = perm[ix0], p1_0 = perm[ix0 + 1];
            int32_t p0_1 = perm[ix1], p1_1 = perm[ix1 + 1];
            int32_t p0_2 = perm[ix2], p1_2 = perm[ix2 + 1];
            int32_t p0_3 = perm[ix3], p1_3 = perm[ix3 + 1];

            __m256d res = eval_8corners_avx2(
                perm,
                perm[p0_0 + iy0], perm[p0_1 + iy1], perm[p0_2 + iy2], perm[p0_3 + iy3],
                perm[p0_0 + iy0 + 1], perm[p0_1 + iy1 + 1], perm[p0_2 + iy2 + 1], perm[p0_3 + iy3 + 1],
                perm[p1_0 + iy0], perm[p1_1 + iy1], perm[p1_2 + iy2], perm[p1_3 + iy3],
                perm[p1_0 + iy0 + 1], perm[p1_1 + iy1 + 1], perm[p1_2 + iy2 + 1], perm[p1_3 + iy3 + 1],
                iz0_0, iz0_1, iz0_2, iz0_3, iz1_0, iz1_1, iz1_2, iz1_3,
                xf, xf1, yf, yf1, zf, zf1, smoothstep4(xf), smoothstep4(yf), smoothstep4(zf));
            __m256d val = _mm256_mul_pd(res, vscale);
            if (firstOct) {
                _mm256_storeu_pd(out + i, val);
            } else {
                _mm256_storeu_pd(out + i, _mm256_add_pd(_mm256_loadu_pd(out + i), val));
            }
        }

        for (; i < count; i++) {
            double dx = wrap_coord((double)bx[i] * xFactorS) + xo;
            double dy = wrap_coord((double)by[i] * yFactorS) + yo;
            double dz = wrap_coord((double)bz[i] * xFactorS) + zo;
            int32_t ix = fast_floor(dx), iy = fast_floor(dy), iz = fast_floor(dz);
            double xf = dx - (double)ix, yf = dy - (double)iy, zf = dz - (double)iz;
            int32_t ix0 = ix & 255, iy0 = iy & 255, iz0 = iz & 255;
            int32_t p0 = perm[ix0], p1 = perm[ix0 + 1];
            double val = eval_8corners_scalar(
                perm, perm[p0 + iy0], perm[p0 + iy0 + 1], perm[p1 + iy0], perm[p1 + iy0 + 1],
                iz0, (iz0 + 1) & 255, xf, xf - 1.0, yf, yf - 1.0, zf, zf - 1.0,
                smoothstep_d(xf), smoothstep_d(yf), smoothstep_d(zf)) * scale;
            if (firstOct) out[i] = val;
            else out[i] += val;
        }
    }
}

// Separable 4x8x4 lattice cell evaluator matching layout idx = (layer << 4) | (x << 2) | z.
// Uses a single-cube fast path (12 perm lookups per octave) when all 128 samples lie in one lattice cell.
CHUNKING_EXPORT void chunking_avx2_normal_cell4x8x4(
    const OctaveDesc* octs,
    int32_t numOctaves,
    const int32_t* bx,
    const int32_t* by,
    const int32_t* bz,
    double xzScale,
    double yScale,
    double* out
) {
    if (numOctaves <= 0) {
        for (int32_t i = 0; i < 128; i++) out[i] = 0.0;
        return;
    }

    for (int32_t o = 0; o < numOctaves; o++) {
        const OctaveDesc* oct = octs + o;
        const double factor = oct->factor;
        const double scale = oct->scale;
        const double xo = oct->xo, yo = oct->yo, zo = oct->zo;
        const uint8_t* perm = oct->perm;
        const bool firstOct = (o == 0);
        const double xzFactor = xzScale * factor;
        const double yFactor = yScale * factor;
        const __m256d vscale = _mm256_set1_pd(scale);

        int32_t ix[4], iz0[4], iz1[4], p0[4], p1[4];
        double xf[4], xf1[4], u[4];
        double zfArr[4], zf1Arr[4], wArr[4];
        for (int32_t x = 0; x < 4; x++) {
            double dx = wrap_coord((double)bx[x << 2] * xzFactor) + xo;
            int32_t fx = fast_floor(dx);
            ix[x] = fx;
            int32_t mx = fx & 255;
            p0[x] = perm[mx];
            p1[x] = perm[mx + 1];
            double rem = dx - (double)fx;
            xf[x] = rem;
            xf1[x] = rem - 1.0;
            u[x] = smoothstep_d(rem);
        }
        for (int32_t z = 0; z < 4; z++) {
            double dz = wrap_coord((double)bz[z] * xzFactor) + zo;
            int32_t fz = fast_floor(dz);
            int32_t mz = fz & 255;
            iz0[z] = mz;
            iz1[z] = (mz + 1) & 255;
            double rem = dz - (double)fz;
            zfArr[z] = rem;
            zf1Arr[z] = rem - 1.0;
            wArr[z] = smoothstep_d(rem);
        }

        const __m256d vzf = _mm256_loadu_pd(zfArr);
        const __m256d vzf1 = _mm256_loadu_pd(zf1Arr);
        const __m256d vw = _mm256_loadu_pd(wArr);

        int32_t iy[8];
        double yf[8], yf1[8], v[8];
        for (int32_t y = 0; y < 8; y++) {
            double dy = wrap_coord((double)by[y << 4] * yFactor) + yo;
            int32_t fy = fast_floor(dy);
            iy[y] = fy;
            double rem = dy - (double)fy;
            yf[y] = rem;
            yf1[y] = rem - 1.0;
            v[y] = smoothstep_d(rem);
        }

        const bool sameX = (ix[0] == ix[1]) && (ix[0] == ix[2]) && (ix[0] == ix[3]);
        const bool sameZ = (iz0[0] == iz0[1]) && (iz0[0] == iz0[2]) && (iz0[0] == iz0[3]);
        const bool sameY = (iy[0] == iy[1]) && (iy[0] == iy[2]) && (iy[0] == iy[3])
                        && (iy[0] == iy[4]) && (iy[0] == iy[5]) && (iy[0] == iy[6]) && (iy[0] == iy[7]);

        if (sameX && sameZ && sameY) {
            // Single lattice cube: 12 perm lookups total for the entire 4x8x4 cell.
            const int32_t my = iy[0] & 255;
            const int32_t k = perm[p0[0] + my];
            const int32_t l = perm[p0[0] + my + 1];
            const int32_t m = perm[p1[0] + my];
            const int32_t n = perm[p1[0] + my + 1];
            const int32_t za = iz0[0];
            const int32_t zb = iz1[0];

            const int h000 = perm[k + za] & 15, h100 = perm[m + za] & 15;
            const int h010 = perm[l + za] & 15, h110 = perm[n + za] & 15;
            const int h001 = perm[k + zb] & 15, h101 = perm[m + zb] & 15;
            const int h011 = perm[l + zb] & 15, h111 = perm[n + zb] & 15;

            const __m256d vgz000 = _mm256_mul_pd(_mm256_set1_pd(GZ[h000]), vzf);
            const __m256d vgz100 = _mm256_mul_pd(_mm256_set1_pd(GZ[h100]), vzf);
            const __m256d vgz010 = _mm256_mul_pd(_mm256_set1_pd(GZ[h010]), vzf);
            const __m256d vgz110 = _mm256_mul_pd(_mm256_set1_pd(GZ[h110]), vzf);
            const __m256d vgz001 = _mm256_mul_pd(_mm256_set1_pd(GZ[h001]), vzf1);
            const __m256d vgz101 = _mm256_mul_pd(_mm256_set1_pd(GZ[h101]), vzf1);
            const __m256d vgz011 = _mm256_mul_pd(_mm256_set1_pd(GZ[h011]), vzf1);
            const __m256d vgz111 = _mm256_mul_pd(_mm256_set1_pd(GZ[h111]), vzf1);

            for (int32_t y = 0; y < 8; y++) {
                const double gy0 = yf[y], gy1 = yf1[y];
                const __m256d vv = _mm256_set1_pd(v[y]);
                const double gy0_000 = GY[h000] * gy0, gy0_100 = GY[h100] * gy0;
                const double gy1_010 = GY[h010] * gy1, gy1_110 = GY[h110] * gy1;
                const double gy0_001 = GY[h001] * gy0, gy0_101 = GY[h101] * gy0;
                const double gy1_011 = GY[h011] * gy1, gy1_111 = GY[h111] * gy1;
                const int32_t yOff = y << 4;

                for (int32_t x = 0; x < 4; x++) {
                    const double x0 = xf[x], x1 = xf1[x];
                    const __m256d vu = _mm256_set1_pd(u[x]);

                    __m256d d000 = _mm256_add_pd(_mm256_set1_pd(GX[h000] * x0 + gy0_000), vgz000);
                    __m256d d100 = _mm256_add_pd(_mm256_set1_pd(GX[h100] * x1 + gy0_100), vgz100);
                    __m256d d010 = _mm256_add_pd(_mm256_set1_pd(GX[h010] * x0 + gy1_010), vgz010);
                    __m256d d110 = _mm256_add_pd(_mm256_set1_pd(GX[h110] * x1 + gy1_110), vgz110);
                    __m256d d001 = _mm256_add_pd(_mm256_set1_pd(GX[h001] * x0 + gy0_001), vgz001);
                    __m256d d101 = _mm256_add_pd(_mm256_set1_pd(GX[h101] * x1 + gy0_101), vgz101);
                    __m256d d011 = _mm256_add_pd(_mm256_set1_pd(GX[h011] * x0 + gy1_011), vgz011);
                    __m256d d111 = _mm256_add_pd(_mm256_set1_pd(GX[h111] * x1 + gy1_111), vgz111);

                    __m256d x00 = lerp4(vu, d000, d100);
                    __m256d x10 = lerp4(vu, d010, d110);
                    __m256d x01 = lerp4(vu, d001, d101);
                    __m256d x11 = lerp4(vu, d011, d111);
                    __m256d res = _mm256_mul_pd(lerp4(vw, lerp4(vv, x00, x10), lerp4(vv, x01, x11)), vscale);

                    double* dst = out + yOff + (x << 2);
                    if (firstOct) {
                        _mm256_storeu_pd(dst, res);
                    } else {
                        _mm256_storeu_pd(dst, _mm256_add_pd(_mm256_loadu_pd(dst), res));
                    }
                }
            }
            continue;
        }

        // General straddling 4x8x4 cell with separable Z/X/Y AVX2 blending.
        for (int32_t y = 0; y < 8; y++) {
            const int32_t my = iy[y] & 255;
            const __m256d vyf = _mm256_set1_pd(yf[y]);
            const __m256d vyf1 = _mm256_set1_pd(yf1[y]);
            const __m256d vv = _mm256_set1_pd(v[y]);
            const int32_t yOff = y << 4;

            for (int32_t x = 0; x < 4; x++) {
                const int32_t k = perm[p0[x] + my];
                const int32_t l = perm[p0[x] + my + 1];
                const int32_t m = perm[p1[x] + my];
                const int32_t n = perm[p1[x] + my + 1];

                const __m256d vxf = _mm256_set1_pd(xf[x]);
                const __m256d vxf1 = _mm256_set1_pd(xf1[x]);
                const __m256d vu = _mm256_set1_pd(u[x]);

                __m256d res = eval_8corners_avx2(
                    perm,
                    k, k, k, k,
                    l, l, l, l,
                    m, m, m, m,
                    n, n, n, n,
                    iz0[0], iz0[1], iz0[2], iz0[3],
                    iz1[0], iz1[1], iz1[2], iz1[3],
                    vxf, vxf1, vyf, vyf1, vzf, vzf1,
                    vu, vv, vw);
                __m256d val = _mm256_mul_pd(res, vscale);
                double* dst = out + yOff + (x << 2);
                if (firstOct) {
                    _mm256_storeu_pd(dst, val);
                } else {
                    _mm256_storeu_pd(dst, _mm256_add_pd(_mm256_loadu_pd(dst), val));
                }
            }
        }
    }
}

// ---- 4. Blended noise ----

static CHUNKING_FORCEINLINE void eval_blended_octave_avx2(
    const BlendedOctaveDesc* oct,
    double xBase,
    double zBase,
    const int32_t* by,
    double* acc,
    int32_t start,
    int32_t end,
    int32_t maskMode, // 0=all, 1=skip blend>=1.0, 2=skip blend<=0.0
    const double* blendArr
) {
    const double yFactor = oct->yFactor;
    const double smearYScale = oct->smearYScale;
    const double invSmearYScale = oct->invSmearYScale;
    const double invWeight = oct->invWeight;
    const double yo = oct->yo;
    const uint8_t* perm = oct->perm;

    ColumnXZ xz = prepare_column_xz(perm, xBase * oct->xzScale, zBase * oct->xzScale, oct->xo, oct->zo);
    const bool hasSmear = (smearYScale != 0.0);

    const __m256d vu = _mm256_set1_pd(xz.u), vw = _mm256_set1_pd(xz.w);
    const __m256d vyFactor = _mm256_set1_pd(yFactor), vyo = _mm256_set1_pd(yo);
    const __m256d vInvWeight = _mm256_set1_pd(invWeight);
    const __m256d vone = _mm256_set1_pd(1.0), vzero = _mm256_setzero_pd();
    const __m256d vxf = _mm256_set1_pd(xz.xf), vxf1 = _mm256_set1_pd(xz.xf1);
    const __m256d vzf = _mm256_set1_pd(xz.zf), vzf1 = _mm256_set1_pd(xz.zf1);
    const __m256d vSmear = _mm256_set1_pd(smearYScale), vInvSmear = _mm256_set1_pd(invSmearYScale);
    const __m256d vEps = _mm256_set1_pd(SHIFT_UP_EPSILON);

    int32_t prevIy = INT32_MIN;
    YSlabCoeffs slab{};

    int32_t i = start;
    for (; i + 3 < end; i += 4) {
        if (maskMode == 1 && _mm256_movemask_pd(_mm256_cmp_pd(_mm256_loadu_pd(blendArr + i), vone, _CMP_LT_OQ)) == 0) {
            continue;
        }
        if (maskMode == 2 && _mm256_movemask_pd(_mm256_cmp_pd(_mm256_loadu_pd(blendArr + i), vzero, _CMP_GT_OQ)) == 0) {
            continue;
        }

        __m128i by4 = _mm_loadu_si128((const __m128i*)(by + i));
        __m256d yScaled = _mm256_mul_pd(_mm256_cvtepi32_pd(by4), vyFactor);
        __m256d dy = _mm256_add_pd(wrap_coord4(yScaled), vyo);
        __m256d vyFloor = _mm256_floor_pd(dy);
        __m256d vyf = _mm256_sub_pd(dy, vyFloor);

        __m256d vWeirdY = vyf;
        if (hasSmear) {
            __m256d useScaled = _mm256_and_pd(
                _mm256_cmp_pd(yScaled, vzero, _CMP_GE_OQ),
                _mm256_cmp_pd(yScaled, vyf, _CMP_LT_OQ));
            __m256d vc = _mm256_blendv_pd(vyf, yScaled, useScaled);
            __m256d vq = _mm256_floor_pd(_mm256_add_pd(_mm256_mul_pd(vc, vInvSmear), vEps));
            vWeirdY = _mm256_sub_pd(vyf, _mm256_mul_pd(vq, vSmear));
        }

        __m128i iy4 = _mm256_cvttpd_epi32(vyFloor);
        int32_t iy0 = _mm_cvtsi128_si32(iy4);
        const bool uniformSlab = _mm_movemask_epi8(_mm_cmpeq_epi32(iy4, _mm_shuffle_epi32(iy4, 0))) == 0xFFFF;

        __m256d vv = smoothstep4(vyf);
        __m256d val;
        if (uniformSlab) {
            if (iy0 != prevIy) {
                prevIy = iy0;
                slab = compute_y_slab(xz, perm, iy0);
            }
            __m256d y0 = _mm256_add_pd(slab.vlc0, _mm256_mul_pd(slab.vls0, vWeirdY));
            __m256d y1 = _mm256_add_pd(slab.vlc1, _mm256_mul_pd(slab.vls1, vWeirdY));
            val = _mm256_mul_pd(lerp4(vv, y0, y1), vInvWeight);
        } else {
            int32_t iy1 = _mm_extract_epi32(iy4, 1);
            int32_t iy2 = _mm_extract_epi32(iy4, 2);
            int32_t iy3 = _mm_extract_epi32(iy4, 3);
            __m256d vwy1 = _mm256_sub_pd(vWeirdY, vone);
            int32_t a0 = iy0 & 255, a1 = iy1 & 255, a2 = iy2 & 255, a3 = iy3 & 255;
            __m256d res = eval_8corners_avx2(
                perm,
                perm[xz.p0 + a0], perm[xz.p0 + a1], perm[xz.p0 + a2], perm[xz.p0 + a3],
                perm[xz.p0 + a0 + 1], perm[xz.p0 + a1 + 1], perm[xz.p0 + a2 + 1], perm[xz.p0 + a3 + 1],
                perm[xz.p1 + a0], perm[xz.p1 + a1], perm[xz.p1 + a2], perm[xz.p1 + a3],
                perm[xz.p1 + a0 + 1], perm[xz.p1 + a1 + 1], perm[xz.p1 + a2 + 1], perm[xz.p1 + a3 + 1],
                xz.iz0, xz.iz0, xz.iz0, xz.iz0, xz.iz1, xz.iz1, xz.iz1, xz.iz1,
                vxf, vxf1, vWeirdY, vwy1, vzf, vzf1, vu, vv, vw);
            val = _mm256_mul_pd(res, vInvWeight);
        }
        _mm256_storeu_pd(acc + i, _mm256_add_pd(_mm256_loadu_pd(acc + i), val));
    }

    for (; i < end; i++) {
        if (maskMode == 1 && blendArr[i] >= 1.0) continue;
        if (maskMode == 2 && blendArr[i] <= 0.0) continue;

        double yScaled = (double)by[i] * yFactor;
        double dy = wrap_coord(yScaled) + yo;
        int32_t iy = fast_floor(dy);
        double yf = dy - (double)iy;
        double weirdY = yf;
        if (hasSmear) {
            double c = (yScaled >= 0.0 && yScaled < yf) ? yScaled : yf;
            weirdY = yf - (double)fast_floor(c * invSmearYScale + SHIFT_UP_EPSILON) * smearYScale;
        }
        if (iy != prevIy) {
            prevIy = iy;
            slab = compute_y_slab(xz, perm, iy);
        }
        acc[i] += lerp_d(smoothstep_d(yf), slab.lc0 + slab.ls0 * weirdY, slab.lc1 + slab.ls1 * weirdY) * invWeight;
    }
}

CHUNKING_EXPORT void chunking_avx2_blended_col(
    const BlendedOctaveDesc* octs,
    int32_t numMain,
    int32_t numMin,
    int32_t numMax,
    double dx,
    double dz,
    double fx,
    double fz,
    const int32_t* by,
    int32_t startIdx,
    double* out,
    int32_t totalCount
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
            eval_blended_octave_avx2(mainOcts + o, fx, fz, byTile, mainBuf, 0, tile, 0, nullptr);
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
                eval_blended_octave_avx2(minOcts + o, dx, dz, byTile, minBuf, minFirst, minLast, anyMax ? 1 : 0, mainBuf);
            }
        }
        if (anyMax) {
            for (int32_t i = maxFirst; i < maxLast; i++) maxBuf[i] = 0.0;
            for (int32_t o = 0; o < numMax; o++) {
                eval_blended_octave_avx2(maxOcts + o, dx, dz, byTile, maxBuf, maxFirst, maxLast, anyMin ? 2 : 0, mainBuf);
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
                double b = mainBuf[i];
                if (!(b == b)) {
                    outTile[i] = b;
                    continue;
                }
                double res;
                if (b <= 0.0) res = minBuf[i] / 512.0;
                else if (b >= 1.0) res = maxBuf[i] / 512.0;
                else {
                    double lo = minBuf[i] / 512.0;
                    res = lo + b * (maxBuf[i] / 512.0 - lo);
                }
                outTile[i] = res / 128.0;
            }
        }

        baseOff += tile;
        rem -= tile;
    }
}

// ---- 5. Biome R-tree search ----

// Must match NativeAvx2.packFlatRTreeNodes layout (64 bytes, 1 L1 cache line).
struct alignas(64) FlatRTreeNode {
    int32_t lo[6];
    int64_t offsetSq;
    int32_t hi[6];
    int32_t childStart;
    int32_t childEnd;
};

static_assert(sizeof(FlatRTreeNode) == 64, "FlatRTreeNode must be 64 bytes");

static CHUNKING_FORCEINLINE int64_t dist7_node_avx2(
    const FlatRTreeNode* node, __m256i vtarget, __m256i vmask
) {
    __m256i vlo = _mm256_loadu_si256((const __m256i*)node->lo);
    __m256i vhi = _mm256_loadu_si256((const __m256i*)node->hi);

    __m256i vhiMinus1 = _mm256_sub_epi32(vhi, _mm256_set1_epi32(1));
    __m256i dHi = _mm256_sub_epi32(_mm256_max_epi32(vtarget, vhiMinus1), vhiMinus1);
    __m256i dLo = _mm256_sub_epi32(vlo, _mm256_min_epi32(vtarget, vlo));
    __m256i d = _mm256_and_si256(_mm256_or_si256(dHi, dLo), vmask);

    __m256i sqEven = _mm256_mul_epu32(d, d);
    __m256i dOdd = _mm256_srli_epi64(d, 32);
    __m256i sqOdd = _mm256_mul_epu32(dOdd, dOdd);
    __m256i sum4 = _mm256_add_epi64(sqEven, sqOdd);

    __m128i sum2 = _mm_add_epi64(_mm256_castsi256_si128(sum4), _mm256_extracti128_si256(sum4, 1));
    int64_t dist6 = _mm_cvtsi128_si64(_mm_add_epi64(sum2, _mm_unpackhi_epi64(sum2, sum2)));
    return dist6 + node->offsetSq;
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

static CHUNKING_FORCEINLINE int32_t search_tree_avx2(
    const FlatRTreeNode* nodes, int32_t rootStart, int32_t rootEnd,
    int32_t* dfsCur, int32_t* dfsEnd, int64_t minDist, __m256i vtarget, __m256i vmask6
) {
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
        int64_t cd = dist7_node_avx2(node, vtarget, vmask6);
        if (minDist > cd) {
            int32_t cs = node->childStart;
            if (cs < 0) {
                if (cd == 0) return idx;
                minDist = cd;
                bestIdx = idx;
            } else {
                if (sp + 1 >= RTREE_DFS_STACK_CAP) return INT32_MIN;
                sp++;
                dfsCur[sp] = cs;
                dfsEnd[sp] = node->childEnd;
            }
        }
    }
    return bestIdx;
}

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

    const __m256i vmask6 = _mm256_setr_epi32(-1, -1, -1, -1, -1, -1, 0, 0);
    const __m256i vmask5 = _mm256_setr_epi32(-1, -1, -1, -1,  0, -1, 0, 0);
    const __m256i vtargetBase = _mm256_setr_epi32(t0, t1, t2, t3, 0, t5, 0, 0);

    int32_t curLeafIdx = (seedLeafIdx >= 0 && seedLeafIdx < nodeCount && nodes[seedLeafIdx].childStart < 0)
        ? seedLeafIdx : -1;
    int64_t curLeafDMin = 0, curLeafDMax = 0, curLeafBaseDist = 0;
    if (curLeafIdx >= 0) {
        const FlatRTreeNode* leaf = nodes + curLeafIdx;
        curLeafDMin = (int64_t)leaf->lo[4];
        curLeafDMax = (int64_t)leaf->hi[4];
        curLeafBaseDist = dist7_node_avx2(leaf, vtargetBase, vmask5);
    }

    const int32_t rootStart = nodes[0].childStart;
    const int32_t rootEnd = nodes[0].childEnd;
    if (rootStart < 0 || rootEnd > nodeCount || rootStart >= rootEnd) return INT32_MIN;

    int32_t dfsCur[RTREE_DFS_STACK_CAP];
    int32_t dfsEnd[RTREE_DFS_STACK_CAP];
    int64_t prevD = INT64_MIN;
    bool hasPrev = false;

    for (int32_t yi = 0; yi < count; yi++) {
        const int32_t t4 = depths[yi];
        const int64_t d = (int64_t)t4;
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
            int64_t dd = d >= curLeafDMax ? (d - curLeafDMax + 1) : (d < curLeafDMin ? (curLeafDMin - d) : 0);
            int64_t dist = curLeafBaseDist + dd * dd;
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

        const __m256i vtarget = _mm256_setr_epi32(t0, t1, t2, t3, t4, t5, 0, 0);
        int32_t winIdx = search_tree_avx2(nodes, rootStart, rootEnd, dfsCur, dfsEnd, minDist, vtarget, vmask6);
        if (winIdx == INT32_MIN) return INT32_MIN;
        if (winIdx >= 0) {
            curLeafIdx = winIdx;
            const FlatRTreeNode* leaf = nodes + winIdx;
            curLeafDMin = (int64_t)leaf->lo[4];
            curLeafDMax = (int64_t)leaf->hi[4];
            curLeafBaseDist = dist7_node_avx2(leaf, vtargetBase, vmask5);
        }

        hasPrev = true;
        prevD = d;
        outLeafIdx[yi] = curLeafIdx;
    }

    return curLeafIdx;
}


// ---- 7. MC 26.3 Float32 DensityBuffer Perlin / SmearedPerlin volume kernel ----
static CHUNKING_FORCEINLINE __m256 lerp_ps(__m256 t, __m256 a, __m256 b) {
    return _mm256_add_ps(a, _mm256_mul_ps(t, _mm256_sub_ps(b, a)));
}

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

static CHUNKING_FORCEINLINE void eval_octave_f32_core(
    const uint8_t* p, // doubled perm[512]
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
    float* out,
    const float* maskArr,
    int32_t maskMode, // 0=all, 1=skip mask==1.0f, 2=skip mask==0.0f
    int32_t overwrite // 0=add (+=), 1=overwrite (=)
) {
    static const float GX_F[16] = { 1, -1, 1, -1, 1, -1, 1, -1, 0,  0,  0,  0, 1,  0, -1,  0 };
    static const float GY_F[16] = { 1,  1,-1, -1, 0,  0, 0,  0, 1, -1,  1, -1, 1, -1,  1, -1 };
    static const float GZ_F[16] = { 0,  0, 0,  0, 1,  1,-1, -1, 1,  1, -1, -1, 0,  1,  0, -1 };

    const __m256 vOne = _mm256_set1_ps(1.0f);
    const __m256 vZero = _mm256_setzero_ps();
    const __m256 vFactor = _mm256_set1_ps(factor);

    int32_t idx = 0;
    for (int32_t xi = 0; xi < sizeX; xi++) {
        const int32_t ix = xGrid[xi] & 255;
        const float fx = fxArr[xi];
        const float fx1 = fx - 1.0f;
        const float sx = sxArr[xi];
        const int32_t px0 = (int32_t)p[ix];
        const int32_t px1 = (int32_t)p[ix + 1];

        for (int32_t zi = 0; zi < sizeZ; zi++) {
            if (maskMode != 0) {
                const __m256 vSkip = (maskMode == 1) ? vOne : vZero;
                int32_t my = 0;
                bool anyActive = false;
                for (; my + 8 <= sizeY; my += 8) {
                    if (_mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(maskArr + idx + my), vSkip, _CMP_NEQ_UQ)) != 0) {
                        anyActive = true;
                        break;
                    }
                }
                if (!anyActive) {
                    const float skipVal = (maskMode == 1) ? 1.0f : 0.0f;
                    for (; my < sizeY; my++) {
                        if (maskArr[idx + my] != skipVal) {
                            anyActive = true;
                            break;
                        }
                    }
                }
                if (!anyActive) {
                    idx += sizeY;
                    continue;
                }
            }

            const int32_t iz = zGrid[zi] & 255;
            const int32_t iz1 = (iz + 1) & 255;
            const float fz = fzArr[zi];
            const float fz1 = fz - 1.0f;
            const float sz = szArr[zi];

            // precompute 16-entry gradient dot contributions for this (x,z) column
            float gx0z0[16], gx1z0[16], gx0z1[16], gx1z1[16];
            for (int g = 0; g < 16; g++) {
                const float gz0 = GZ_F[g] * fz;
                const float gz1 = GZ_F[g] * fz1;
                const float gx0 = GX_F[g] * fx;
                const float gx1 = GX_F[g] * fx1;
                gx0z0[g] = gx0 + gz0;
                gx1z0[g] = gx1 + gz0;
                gx0z1[g] = gx0 + gz1;
                gx1z1[g] = gx1 + gz1;
            }

            int32_t lastY = INT32_MIN;
            float c0 = 0.0f, s0 = 0.0f, c1 = 0.0f, s1 = 0.0f;
            __m256 vc0 = vZero, vs0 = vZero, vc1 = vZero, vs1 = vZero;
            bool vecValid = false;

            int32_t yi = 0;
            while (yi + 8 <= sizeY) {
                int activeMask = 0xFF;
                if (maskMode == 1) {
                    activeMask = _mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(maskArr + idx), vOne, _CMP_NEQ_UQ));
                    if (activeMask == 0) {
                        idx += 8;
                        yi += 8;
                        continue;
                    }
                } else if (maskMode == 2) {
                    activeMask = _mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(maskArr + idx), vZero, _CMP_NEQ_UQ));
                    if (activeMask == 0) {
                        idx += 8;
                        yi += 8;
                        continue;
                    }
                }

                const int32_t iy0 = yGrid[yi];
                if (iy0 == yGrid[yi + 7] && iy0 == yGrid[yi + 1] && iy0 == yGrid[yi + 2]
                    && iy0 == yGrid[yi + 3] && iy0 == yGrid[yi + 4] && iy0 == yGrid[yi + 5]
                    && iy0 == yGrid[yi + 6]) {
                    if (iy0 != lastY) {
                        lastY = iy0;
                        const int32_t py00 = (int32_t)p[(px0 + iy0) & 255];
                        const int32_t py01 = (int32_t)p[(px0 + iy0 + 1) & 255];
                        const int32_t py10 = (int32_t)p[(px1 + iy0) & 255];
                        const int32_t py11 = (int32_t)p[(px1 + iy0 + 1) & 255];

                        const int32_t g000 = p[py00 + iz] & 15, g100 = p[py10 + iz] & 15;
                        const int32_t g010 = p[py01 + iz] & 15, g110 = p[py11 + iz] & 15;
                        const int32_t g001 = p[py00 + iz1] & 15, g101 = p[py10 + iz1] & 15;
                        const int32_t g011 = p[py01 + iz1] & 15, g111 = p[py11 + iz1] & 15;

                        c0 = lerp_f32(sz, lerp_f32(sx, gx0z0[g000], gx1z0[g100]), lerp_f32(sx, gx0z1[g001], gx1z1[g101]));
                        s0 = lerp_f32(sz, lerp_f32(sx, GY_F[g000],  GY_F[g100]),  lerp_f32(sx, GY_F[g001],  GY_F[g101]));
                        c1 = lerp_f32(sz, lerp_f32(sx, gx0z0[g010], gx1z0[g110]), lerp_f32(sx, gx0z1[g011], gx1z1[g111]));
                        s1 = lerp_f32(sz, lerp_f32(sx, GY_F[g010],  GY_F[g110]),  lerp_f32(sx, GY_F[g011],  GY_F[g111]));
                        vecValid = false;
                    }
                    if (!vecValid) {
                        vc0 = _mm256_set1_ps(c0);
                        vs0 = _mm256_set1_ps(s0);
                        vc1 = _mm256_set1_ps(c1);
                        vs1 = _mm256_set1_ps(s1);
                        vecValid = true;
                    }
                    const __m256 vFy  = _mm256_loadu_ps(fyArr + yi);
                    const __m256 vFy1 = _mm256_sub_ps(vFy, vOne);
                    const __m256 vSy  = _mm256_loadu_ps(syArr + yi);
                    const __m256 v = lerp_ps(
                        vSy,
                        _mm256_add_ps(vc0, _mm256_mul_ps(vs0, vFy)),
                        _mm256_add_ps(vc1, _mm256_mul_ps(vs1, vFy1))
                    );
                    const __m256 scaled = _mm256_mul_ps(vFactor, v);
                    if (overwrite) {
                        _mm256_storeu_ps(out + idx, scaled);
                    } else {
                        _mm256_storeu_ps(out + idx, _mm256_add_ps(_mm256_loadu_ps(out + idx), scaled));
                    }
                    idx += 8;
                    yi += 8;
                } else {
                    // non-uniform iy: stay in registers with zero stack-array spill
                    for (int32_t k = 0; k < 8; k++) {
                        if (maskMode != 0 && ((activeMask & (1 << k)) == 0)) {
                            continue;
                        }
                        const int32_t iy = yGrid[yi + k];
                        if (iy != lastY) {
                            if (lastY != INT32_MIN && iy == lastY + 1) {
                                c0 = c1;
                                s0 = s1;
                            } else {
                                const int32_t py00 = (int32_t)p[(px0 + iy) & 255];
                                const int32_t py10 = (int32_t)p[(px1 + iy) & 255];
                                const int32_t g000 = p[py00 + iz] & 15, g100 = p[py10 + iz] & 15;
                                const int32_t g001 = p[py00 + iz1] & 15, g101 = p[py10 + iz1] & 15;
                                c0 = lerp_f32(sz, lerp_f32(sx, gx0z0[g000], gx1z0[g100]), lerp_f32(sx, gx0z1[g001], gx1z1[g101]));
                                s0 = lerp_f32(sz, lerp_f32(sx, GY_F[g000],  GY_F[g100]),  lerp_f32(sx, GY_F[g001],  GY_F[g101]));
                            }
                            lastY = iy;
                            const int32_t py01 = (int32_t)p[(px0 + iy + 1) & 255];
                            const int32_t py11 = (int32_t)p[(px1 + iy + 1) & 255];
                            const int32_t g010 = p[py01 + iz] & 15, g110 = p[py11 + iz] & 15;
                            const int32_t g011 = p[py01 + iz1] & 15, g111 = p[py11 + iz1] & 15;
                            c1 = lerp_f32(sz, lerp_f32(sx, gx0z0[g010], gx1z0[g110]), lerp_f32(sx, gx0z1[g011], gx1z1[g111]));
                            s1 = lerp_f32(sz, lerp_f32(sx, GY_F[g010],  GY_F[g110]),  lerp_f32(sx, GY_F[g011],  GY_F[g111]));
                            vecValid = false;
                        }
                        const float fy = fyArr[yi + k];
                        const float v = lerp_f32(syArr[yi + k], c0 + s0 * fy, c1 + s1 * (fy - 1.0f));
                        if (overwrite) {
                            out[idx + k] = factor * v;
                        } else {
                            out[idx + k] += factor * v;
                        }
                    }
                    idx += 8;
                    yi += 8;
                }
            }
            for (; yi < sizeY; yi++) {
                if ((maskMode == 1 && maskArr[idx] == 1.0f) || (maskMode == 2 && maskArr[idx] == 0.0f)) {
                    idx++;
                    continue;
                }
                const int32_t iy = yGrid[yi];
                if (iy != lastY) {
                    if (lastY != INT32_MIN && iy == lastY + 1) {
                        c0 = c1;
                        s0 = s1;
                    } else {
                        const int32_t py00 = (int32_t)p[(px0 + iy) & 255];
                        const int32_t py10 = (int32_t)p[(px1 + iy) & 255];
                        const int32_t g000 = p[py00 + iz] & 15, g100 = p[py10 + iz] & 15;
                        const int32_t g001 = p[py00 + iz1] & 15, g101 = p[py10 + iz1] & 15;
                        c0 = lerp_f32(sz, lerp_f32(sx, gx0z0[g000], gx1z0[g100]), lerp_f32(sx, gx0z1[g001], gx1z1[g101]));
                        s0 = lerp_f32(sz, lerp_f32(sx, GY_F[g000],  GY_F[g100]),  lerp_f32(sx, GY_F[g001],  GY_F[g101]));
                    }
                    lastY = iy;
                    const int32_t py01 = (int32_t)p[(px0 + iy + 1) & 255];
                    const int32_t py11 = (int32_t)p[(px1 + iy + 1) & 255];
                    const int32_t g010 = p[py01 + iz] & 15, g110 = p[py11 + iz] & 15;
                    const int32_t g011 = p[py01 + iz1] & 15, g111 = p[py11 + iz1] & 15;
                    c1 = lerp_f32(sz, lerp_f32(sx, gx0z0[g010], gx1z0[g110]), lerp_f32(sx, gx0z1[g011], gx1z1[g111]));
                    s1 = lerp_f32(sz, lerp_f32(sx, GY_F[g010],  GY_F[g110]),  lerp_f32(sx, GY_F[g011],  GY_F[g111]));
                }
                const float fy = fyArr[yi];
                const float v = lerp_f32(syArr[yi], c0 + s0 * fy, c1 + s1 * (fy - 1.0f));
                if (overwrite) {
                    out[idx++] = factor * v;
                } else {
                    out[idx++] += factor * v;
                }
            }
        }
    }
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
    if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;

    uint8_t p[512];
    for (int i = 0; i < 256; i += 32) {
        const __m256i vp = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(perm + i));
        _mm256_storeu_si256(reinterpret_cast<__m256i*>(p + i), vp);
        _mm256_storeu_si256(reinterpret_cast<__m256i*>(p + i + 256), vp);
    }

    eval_octave_f32_core(
        p, xGrid, fxArr, sxArr, yGrid, fyArr, syArr, zGrid, fzArr, szArr,
        sizeX, sizeY, sizeZ, factor, out, nullptr, 0, 0
    );
}

// Packed multi-octave float32 NoiseStack descriptor (576 bytes, matches NativeAvx2.STACK_F32_STRIDE)
struct alignas(32) NoiseStackOctaveF32 {
    double freq;
    double ox;
    double oy;
    double oz;
    double fudgeYScale;
    double invFudgeYScale;
    float amp;
    int32_t smeared;
    uint8_t pad[8];
    uint8_t perm[512];
};

static_assert(sizeof(NoiseStackOctaveF32) == 576, "NoiseStackOctaveF32 must be 576 bytes");

static CHUNKING_FORCEINLINE double fast_floor_exact(double v) {
    return _mm_cvtsd_f64(_mm_floor_sd(_mm_setzero_pd(), _mm_set_sd(v)));
}

static CHUNKING_FORCEINLINE double wrap_coord_f32_ns(double v) {
    return v - fast_floor_exact(v / 33554432.0 + 0.5) * 33554432.0;
}

static CHUNKING_FORCEINLINE float smoothstep_f32_ns(float t) {
    return t * t * t * (t * (t * 6.0f - 15.0f) + 10.0f);
}

static void eval_stack_f32(
    const NoiseStackOctaveF32* octs,
    int32_t numOctaves,
    int32_t minBX, int32_t minBY, int32_t minBZ,
    int32_t stepX, int32_t stepY, int32_t stepZ,
    int32_t sizeX, int32_t sizeY, int32_t sizeZ,
    double xzScale, double yScale, float factor,
    float* out,
    const float* maskArr, int32_t maskMode,
    int32_t overwriteFirst
) {
    if (numOctaves <= 0 || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;
    if (sizeX > 64 || sizeY > 512 || sizeZ > 64) return;

    alignas(32) int32_t xGrid[64];
    alignas(32) float fxArr[64], sxArr[64];
    alignas(32) int32_t yGrid[512];
    alignas(32) float fyArr[512], syArr[512];
    alignas(32) int32_t zGrid[64];
    alignas(32) float fzArr[64], szArr[64];

    static constexpr double WRAP_HALF = 16777216.0;
    static constexpr double EPS = 1.0000000116860974e-7;

    for (int32_t o = 0; o < numOctaves; o++) {
        const NoiseStackOctaveF32& oct = octs[o];
        const double ox = oct.ox, oy = oct.oy, oz = oct.oz;
        const double xzs = xzScale * oct.freq;
        const double ys = yScale * oct.freq;
        const float octFactor = factor * oct.amp;

        const double dx = (double)stepX * xzs;
        const double rsX = (double)minBX * xzs;
        const double reX = (double)(minBX + (int64_t)(sizeX - 1) * stepX) * xzs;
        if (rsX >= -WRAP_HALF && rsX < WRAP_HALF && reX >= -WRAP_HALF && reX < WRAP_HALF) {
            const double bx0 = rsX + ox;
            for (int32_t xi = 0; xi < sizeX; xi++) {
                double x = bx0 + (double)xi * dx;
                int32_t ix = (int32_t)fast_floor_exact(x);
                float fx = (float)(x - (double)ix);
                xGrid[xi] = ix; fxArr[xi] = fx; sxArr[xi] = smoothstep_f32_ns(fx);
            }
        } else {
            for (int32_t xi = 0; xi < sizeX; xi++) {
                double x = wrap_coord_f32_ns((double)(minBX + xi * stepX) * xzs) + ox;
                int32_t ix = (int32_t)fast_floor_exact(x);
                float fx = (float)(x - (double)ix);
                xGrid[xi] = ix; fxArr[xi] = fx; sxArr[xi] = smoothstep_f32_ns(fx);
            }
        }

        const double dy = (double)stepY * ys;
        const double rsY = (double)minBY * ys;
        const double reY = (double)(minBY + (int64_t)(sizeY - 1) * stepY) * ys;
        if (oct.smeared) {
            const double fys = oct.fudgeYScale;
            const double invFys = oct.invFudgeYScale;
            if (rsY >= -WRAP_HALF && rsY < WRAP_HALF && reY >= -WRAP_HALF && reY < WRAP_HALF) {
                const double by0 = rsY + oy;
                for (int32_t yi = 0; yi < sizeY; yi++) {
                    double rawY = rsY + (double)yi * dy;
                    double y = by0 + (double)yi * dy;
                    int32_t iy = (int32_t)fast_floor_exact(y);
                    double fyD = y - (double)iy;
                    double pick = (rawY >= 0.0 && rawY < fyD) ? rawY : fyD;
                    double fudge = fast_floor_exact(pick * invFys + EPS) * fys;
                    yGrid[yi] = iy; fyArr[yi] = (float)(fyD - fudge); syArr[yi] = smoothstep_f32_ns((float)fyD);
                }
            } else {
                for (int32_t yi = 0; yi < sizeY; yi++) {
                    double rawY = (double)(minBY + yi * stepY) * ys;
                    double y = wrap_coord_f32_ns(rawY) + oy;
                    int32_t iy = (int32_t)fast_floor_exact(y);
                    double fyD = y - (double)iy;
                    double pick = (rawY >= 0.0 && rawY < fyD) ? rawY : fyD;
                    double fudge = fast_floor_exact(pick * invFys + EPS) * fys;
                    yGrid[yi] = iy; fyArr[yi] = (float)(fyD - fudge); syArr[yi] = smoothstep_f32_ns((float)fyD);
                }
            }
        } else {
            if (rsY >= -WRAP_HALF && rsY < WRAP_HALF && reY >= -WRAP_HALF && reY < WRAP_HALF) {
                const double by0 = rsY + oy;
                for (int32_t yi = 0; yi < sizeY; yi++) {
                    double y = by0 + (double)yi * dy;
                    int32_t iy = (int32_t)fast_floor_exact(y);
                    float fy = (float)(y - (double)iy);
                    yGrid[yi] = iy; fyArr[yi] = fy; syArr[yi] = smoothstep_f32_ns(fy);
                }
            } else {
                for (int32_t yi = 0; yi < sizeY; yi++) {
                    double y = wrap_coord_f32_ns((double)(minBY + yi * stepY) * ys) + oy;
                    int32_t iy = (int32_t)fast_floor_exact(y);
                    float fy = (float)(y - (double)iy);
                    yGrid[yi] = iy; fyArr[yi] = fy; syArr[yi] = smoothstep_f32_ns(fy);
                }
            }
        }

        const double dz = (double)stepZ * xzs;
        const double rsZ = (double)minBZ * xzs;
        const double reZ = (double)(minBZ + (int64_t)(sizeZ - 1) * stepZ) * xzs;
        if (rsZ >= -WRAP_HALF && rsZ < WRAP_HALF && reZ >= -WRAP_HALF && reZ < WRAP_HALF) {
            const double bz0 = rsZ + oz;
            for (int32_t zi = 0; zi < sizeZ; zi++) {
                double z = bz0 + (double)zi * dz;
                int32_t iz = (int32_t)fast_floor_exact(z);
                float fz = (float)(z - (double)iz);
                zGrid[zi] = iz; fzArr[zi] = fz; szArr[zi] = smoothstep_f32_ns(fz);
            }
        } else {
            for (int32_t zi = 0; zi < sizeZ; zi++) {
                double z = wrap_coord_f32_ns((double)(minBZ + zi * stepZ) * xzs) + oz;
                int32_t iz = (int32_t)fast_floor_exact(z);
                float fz = (float)(z - (double)iz);
                zGrid[zi] = iz; fzArr[zi] = fz; szArr[zi] = smoothstep_f32_ns(fz);
            }
        }

        eval_octave_f32_core(
            oct.perm,
            xGrid, fxArr, sxArr,
            yGrid, fyArr, syArr,
            zGrid, fzArr, szArr,
            sizeX, sizeY, sizeZ,
            octFactor, out,
            maskArr, maskMode,
            (overwriteFirst != 0 && o == 0) ? 1 : 0
        );
    }
}

CHUNKING_EXPORT void chunking_avx2_noise_stack_volume_f32(
    const NoiseStackOctaveF32* octs,
    int32_t numOctaves,
    int32_t minBX, int32_t minBY, int32_t minBZ,
    int32_t stepX, int32_t stepY, int32_t stepZ,
    int32_t sizeX, int32_t sizeY, int32_t sizeZ,
    double xzScale, double yScale, float factor,
    int32_t overwrite,
    float* out
) {
    eval_stack_f32(
        octs, numOctaves,
        minBX, minBY, minBZ,
        stepX, stepY, stepZ,
        sizeX, sizeY, sizeZ,
        xzScale, yScale, factor,
        out, nullptr, 0, overwrite
    );
}

// Single-downcall masked Lerp(alpha, NoiseStack1, NoiseStack2) — skips 8-lane vectors where alpha is 0 or 1
CHUNKING_EXPORT void chunking_avx2_lerp_noise_stack_volume_f32(
    const NoiseStackOctaveF32* octs1, int32_t n1, double xzScale1, double yScale1,
    const NoiseStackOctaveF32* octs2, int32_t n2, double xzScale2, double yScale2,
    int32_t minBX, int32_t minBY, int32_t minBZ,
    int32_t stepX, int32_t stepY, int32_t stepZ,
    int32_t sizeX, int32_t sizeY, int32_t sizeZ,
    float* alphaInOut
) {
    const int32_t total = sizeX * sizeY * sizeZ;
    if (total <= 0 || total > 4096 || sizeX > 64 || sizeY > 512 || sizeZ > 64) return;

    const __m256 vZero = _mm256_setzero_ps();
    const __m256 vOne = _mm256_set1_ps(1.0f);
    bool anyNotZero = false;
    bool anyNotOne = false;
    int32_t si = 0;
    for (; si + 8 <= total; si += 8) {
        __m256 va = _mm256_loadu_ps(alphaInOut + si);
        if (_mm256_movemask_ps(_mm256_cmp_ps(va, vZero, _CMP_NEQ_UQ)) != 0) anyNotZero = true;
        if (_mm256_movemask_ps(_mm256_cmp_ps(va, vOne, _CMP_NEQ_UQ)) != 0) anyNotOne = true;
        if (anyNotZero && anyNotOne) break;
    }
    if (!(anyNotZero && anyNotOne)) {
        for (; si < total; si++) {
            float a = alphaInOut[si];
            if (a != 0.0f) anyNotZero = true;
            if (a != 1.0f) anyNotOne = true;
        }
    }
    if (!anyNotZero) {
        if (n1 > 0) {
            eval_stack_f32(octs1, n1, minBX, minBY, minBZ, stepX, stepY, stepZ, sizeX, sizeY, sizeZ, xzScale1, yScale1, 1.0f, alphaInOut, nullptr, 0, 1);
        }
        return;
    }
    if (!anyNotOne) {
        if (n2 > 0) {
            eval_stack_f32(octs2, n2, minBX, minBY, minBZ, stepX, stepY, stepZ, sizeX, sizeY, sizeZ, xzScale2, yScale2, 1.0f, alphaInOut, nullptr, 0, 1);
        } else {
            for (int32_t i = 0; i < total; i++) alphaInOut[i] = 0.0f;
        }
        return;
    }

    alignas(32) float buf1[4096];
    alignas(32) float buf2[4096];

    if (n1 > 0) {
        eval_stack_f32(octs1, n1, minBX, minBY, minBZ, stepX, stepY, stepZ, sizeX, sizeY, sizeZ, xzScale1, yScale1, 1.0f, buf1, alphaInOut, 1, 1);
    } else {
        for (int32_t i = 0; i < total; i++) buf1[i] = 0.0f;
    }
    if (n2 > 0) {
        eval_stack_f32(octs2, n2, minBX, minBY, minBZ, stepX, stepY, stepZ, sizeX, sizeY, sizeZ, xzScale2, yScale2, 1.0f, buf2, alphaInOut, 2, 1);
    } else {
        for (int32_t i = 0; i < total; i++) buf2[i] = 0.0f;
    }

    int32_t i = 0;
    for (; i + 8 <= total; i += 8) {
        __m256 va = _mm256_loadu_ps(alphaInOut + i);
        __m256 vb1 = _mm256_loadu_ps(buf1 + i);
        __m256 vb2 = _mm256_loadu_ps(buf2 + i);
        __m256 vLerp = _mm256_add_ps(vb1, _mm256_mul_ps(va, _mm256_sub_ps(vb2, vb1)));
        __m256 vRes = _mm256_blendv_ps(vLerp, vb1, _mm256_cmp_ps(va, vZero, _CMP_EQ_OQ));
        vRes = _mm256_blendv_ps(vRes, vb2, _mm256_cmp_ps(va, vOne, _CMP_EQ_OQ));
        _mm256_storeu_ps(alphaInOut + i, vRes);
    }
    for (; i < total; i++) {
        const float a = alphaInOut[i];
        if (a == 0.0f) alphaInOut[i] = buf1[i];
        else if (a == 1.0f) alphaInOut[i] = buf2[i];
        else alphaInOut[i] = buf1[i] + a * (buf2[i] - buf1[i]);
    }
}

// Single-downcall shifted XZ NoiseStack$Perlin volume evaluator (matches ShiftedXzSampler.sampleVolume)
CHUNKING_EXPORT void chunking_avx2_noise_stack_shifted_xz_f32(
    const NoiseStackOctaveF32* octs, int32_t numOctaves,
    const float* shiftX, const float* shiftZ,
    int32_t minBX, int32_t minBY, int32_t minBZ,
    int32_t stepX, int32_t stepY, int32_t stepZ,
    int32_t sizeX, int32_t sizeY, int32_t sizeZ,
    double xzScale, double yScale,
    float* out
) {
    static const float GX_F[16] = { 1, -1, 1, -1, 1, -1, 1, -1, 0,  0,  0,  0, 1,  0, -1,  0 };
    static const float GY_F[16] = { 1,  1,-1, -1, 0,  0, 0,  0, 1, -1,  1, -1, 1, -1,  1, -1 };
    static const float GZ_F[16] = { 0,  0, 0,  0, 1,  1,-1, -1, 1,  1, -1, -1, 0,  1,  0, -1 };

    int32_t idx = 0;
    for (int32_t xi = 0; xi < sizeX; xi++) {
        const double bx = (double)(minBX + xi * stepX) * xzScale;
        for (int32_t zi = 0; zi < sizeZ; zi++) {
            const double bz = (double)(minBZ + zi * stepZ) * xzScale;
            for (int32_t yi = 0; yi < sizeY; yi++) {
                const double xBase = bx + (double)shiftX[idx];
                const double yBase = (double)(minBY + yi * stepY) * yScale;
                const double zBase = bz + (double)shiftZ[idx];
                float acc = 0.0f;
                for (int32_t o = 0; o < numOctaves; o++) {
                    const NoiseStackOctaveF32& oct = octs[o];
                    const double freq = oct.freq;
                    static constexpr double WRAP_HALF = 16777216.0;
                    double cx = xBase * freq;
                    double cy = yBase * freq;
                    double cz = zBase * freq;
                    if (cx < -WRAP_HALF || cx >= WRAP_HALF) cx = wrap_coord_f32_ns(cx);
                    if (cy < -WRAP_HALF || cy >= WRAP_HALF) cy = wrap_coord_f32_ns(cy);
                    if (cz < -WRAP_HALF || cz >= WRAP_HALF) cz = wrap_coord_f32_ns(cz);
                    const double x = cx + oct.ox;
                    const double y = cy + oct.oy;
                    const double z = cz + oct.oz;
                    const int32_t ix = (int32_t)fast_floor_exact(x);
                    const int32_t iy = (int32_t)fast_floor_exact(y);
                    const int32_t iz = (int32_t)fast_floor_exact(z);
                    const float fx = (float)(x - (double)ix), fx1 = fx - 1.0f;
                    const float fy = (float)(y - (double)iy), fy1 = fy - 1.0f;
                    const float fz = (float)(z - (double)iz), fz1 = fz - 1.0f;
                    const uint8_t* p = oct.perm;
                    const int32_t px0 = (int32_t)p[ix & 255];
                    const int32_t px1 = (int32_t)p[(ix + 1) & 255];
                    const int32_t py00 = (int32_t)p[(px0 + iy) & 255];
                    const int32_t py01 = (int32_t)p[(px0 + iy + 1) & 255];
                    const int32_t py10 = (int32_t)p[(px1 + iy) & 255];
                    const int32_t py11 = (int32_t)p[(px1 + iy + 1) & 255];
                    const int32_t iz0 = iz & 255, iz1 = (iz + 1) & 255;
                    const int32_t g000 = p[py00 + iz0] & 15, g100 = p[py10 + iz0] & 15;
                    const int32_t g010 = p[py01 + iz0] & 15, g110 = p[py11 + iz0] & 15;
                    const int32_t g001 = p[py00 + iz1] & 15, g101 = p[py10 + iz1] & 15;
                    const int32_t g011 = p[py01 + iz1] & 15, g111 = p[py11 + iz1] & 15;
                    const float sx = smoothstep_f32_ns(fx);
                    const float sy = smoothstep_f32_ns(fy);
                    const float sz = smoothstep_f32_ns(fz);
                    const float v = lerp3_f32(
                        sx, sy, sz,
                        GX_F[g000] * fx  + GY_F[g000] * fy  + GZ_F[g000] * fz,
                        GX_F[g100] * fx1 + GY_F[g100] * fy  + GZ_F[g100] * fz,
                        GX_F[g010] * fx  + GY_F[g010] * fy1 + GZ_F[g010] * fz,
                        GX_F[g110] * fx1 + GY_F[g110] * fy1 + GZ_F[g110] * fz,
                        GX_F[g001] * fx  + GY_F[g001] * fy  + GZ_F[g001] * fz1,
                        GX_F[g101] * fx1 + GY_F[g101] * fy  + GZ_F[g101] * fz1,
                        GX_F[g011] * fx  + GY_F[g011] * fy1 + GZ_F[g011] * fz1,
                        GX_F[g111] * fx1 + GY_F[g111] * fy1 + GZ_F[g111] * fz1
                    );
                    acc += oct.amp * v;
                }
                out[idx++] = acc;
            }
        }
    }
}

} // extern "C"
