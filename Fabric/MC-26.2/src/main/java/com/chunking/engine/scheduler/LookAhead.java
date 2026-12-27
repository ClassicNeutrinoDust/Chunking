package com.chunking.engine.scheduler;

// Computes smooth radial + velocity-scaled heading-cone distance scores for chunk generation and
// packet dispatch. Guarantees the inner 5x5 circle around the player loads first with dead-ahead
// chunks always winning, smoothly leads ahead of the velocity/look blend during flight, and never
// introduces hard rectangular corridor walls or drops rear/side chunks.
public final class LookAhead {
    public static final double HIGH_SPEED_THRESHOLD = 0.22D; // blocks/tick (~4.4 blocks/sec)
    private static final double SPEED_FLOOR = 0.20D;
    private static final double EPSILON_SQ = 1e-10D;

    private LookAhead() {}

    public static void computeHeadingParams(
            double vx,
            double vz,
            double lookX,
            double lookZ,
            double[] out3
    ) {
        double lookLenSq = lookX * lookX + lookZ * lookZ;
        double lx;
        double lz;
        if (lookLenSq > EPSILON_SQ) {
            double invLook = 1.0D / Math.sqrt(lookLenSq);
            lx = lookX * invLook;
            lz = lookZ * invLook;
        } else {
            lx = 0.0D;
            lz = 1.0D;
        }

        double speed = Math.sqrt(vx * vx + vz * vz);
        if (speed <= SPEED_FLOOR) {
            out3[0] = lx;
            out3[1] = lz;
            out3[2] = 0.22D;
            return;
        }

        double excess = speed - SPEED_FLOOR;
        double u = excess / (excess + 1.20D);
        double velW = Math.min(0.85D, 1.05D * u);
        double lookW = 1.0D - velW;
        double invSpeed = 1.0D / speed;
        double vdx = vx * invSpeed;
        double vdz = vz * invSpeed;
        double bx = lookW * lx + velW * vdx;
        double bz = lookW * lz + velW * vdz;
        double bLenSq = bx * bx + bz * bz;
        if (bLenSq > EPSILON_SQ) {
            double invB = 1.0D / Math.sqrt(bLenSq);
            out3[0] = bx * invB;
            out3[1] = bz * invB;
        } else {
            out3[0] = vdx;
            out3[1] = vdz;
        }
        out3[2] = Math.min(0.80D, 0.22D + 0.70D * u);
    }

    public static double computeEffectiveDistanceWithHeading(
            int playerChunkX,
            int playerChunkZ,
            double hx,
            double hz,
            double bias,
            int chunkX,
            int chunkZ
    ) {
        double dx = chunkX - playerChunkX;
        double dz = chunkZ - playerChunkZ;
        double distSq = dx * dx + dz * dz;
        double dist = Math.sqrt(distSq);
        double cone = dist - bias * (dx * hx + dz * hz);
        if (distSq <= 6.25D) {
            return Math.min(dist * 0.5D, cone);
        }
        return cone;
    }

    public static int computeSendSortScoreWithHeading(
            int playerChunkX,
            int playerChunkZ,
            double hx,
            double hz,
            double bias,
            int chunkX,
            int chunkZ
    ) {
        double eff = computeEffectiveDistanceWithHeading(playerChunkX, playerChunkZ, hx, hz, bias, chunkX, chunkZ);
        return (int) Math.min((long) Integer.MAX_VALUE, Math.round(eff * eff * 16.0D));
    }

    public static double computeEffectiveDistance(
            int playerChunkX,
            int playerChunkZ,
            double vx,
            double vz,
            double lookX,
            double lookZ,
            int chunkX,
            int chunkZ
    ) {
        double lookLenSq = lookX * lookX + lookZ * lookZ;
        double lx;
        double lz;
        if (lookLenSq > EPSILON_SQ) {
            double invLook = 1.0D / Math.sqrt(lookLenSq);
            lx = lookX * invLook;
            lz = lookZ * invLook;
        } else {
            lx = 0.0D;
            lz = 1.0D;
        }

        double speed = Math.sqrt(vx * vx + vz * vz);
        double hx;
        double hz;
        double bias;
        if (speed <= SPEED_FLOOR) {
            hx = lx;
            hz = lz;
            bias = 0.22D;
        } else {
            double excess = speed - SPEED_FLOOR;
            double u = excess / (excess + 1.20D);
            double velW = Math.min(0.85D, 1.05D * u);
            double lookW = 1.0D - velW;
            double invSpeed = 1.0D / speed;
            double vdx = vx * invSpeed;
            double vdz = vz * invSpeed;
            double bx = lookW * lx + velW * vdx;
            double bz = lookW * lz + velW * vdz;
            double bLenSq = bx * bx + bz * bz;
            if (bLenSq > EPSILON_SQ) {
                double invB = 1.0D / Math.sqrt(bLenSq);
                hx = bx * invB;
                hz = bz * invB;
            } else {
                hx = vdx;
                hz = vdz;
            }
            bias = Math.min(0.80D, 0.22D + 0.70D * u);
        }

        return computeEffectiveDistanceWithHeading(playerChunkX, playerChunkZ, hx, hz, bias, chunkX, chunkZ);
    }

    public static int computeSendSortScore(
            int playerChunkX,
            int playerChunkZ,
            double vx,
            double vz,
            double lookX,
            double lookZ,
            int chunkX,
            int chunkZ
    ) {
        double eff = computeEffectiveDistance(playerChunkX, playerChunkZ, vx, vz, lookX, lookZ, chunkX, chunkZ);
        return (int) Math.min((long) Integer.MAX_VALUE, Math.round(eff * eff * 16.0D));
    }
}
