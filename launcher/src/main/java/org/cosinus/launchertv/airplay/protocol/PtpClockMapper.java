package org.cosinus.launchertv.airplay.protocol;

import java.math.BigInteger;

/** Estimates a sender PTP timeline offset from its RTCP time announcements. */
final class PtpClockMapper {

    private static final long NANOS_PER_SECOND = 1000000000L;
    private static final long SAMPLE_MAX_AGE_NANOS = 5000000000L;

    private boolean valid;
    private long clockIdentity;
    private long localOffsetNanos;
    private long lastSampleLocalNanos;

    /**
     * Selects the timeline announced on the AirPlay event channel. The next
     * matching RTCP announce establishes a fresh one-way mapping; an old
     * timeline is never reused across a sender clock transition.
     */
    synchronized void updateTimeline(long identity) {
        if (identity == 0 || (valid && clockIdentity == identity)) {
            return;
        }
        clockIdentity = identity;
        valid = false;
        localOffsetNanos = 0;
        lastSampleLocalNanos = 0;
    }

    /** One-way receive timing is approximate; callers must verify the matching clock identity. */
    synchronized void observe(long identity, long senderPtpNanos, long localReceiveNanos) {
        if (identity == 0 || senderPtpNanos < 0) {
            return;
        }
        long sampleOffset = localReceiveNanos - senderPtpNanos;
        if (!valid || identity != clockIdentity) {
            clockIdentity = identity;
            localOffsetNanos = sampleOffset;
            valid = true;
        } else if (sampleOffset < localOffsetNanos) {
            // Keep the least delayed sample as the baseline for this short one-way path.
            localOffsetNanos = sampleOffset;
        } else {
            localOffsetNanos += (sampleOffset - localOffsetNanos) / 8;
        }
        lastSampleLocalNanos = localReceiveNanos;
    }

    /** Updates the mapping with a four-timestamp PTP offset sample. */
    synchronized void observeOffset(long identity, long offsetNanos, long localSampleNanos) {
        if (identity == 0) {
            return;
        }
        if (!valid || identity != clockIdentity) {
            clockIdentity = identity;
            localOffsetNanos = offsetNanos;
            valid = true;
        } else if (Math.abs(offsetNanos - localOffsetNanos) > 1000000L) {
            localOffsetNanos = offsetNanos;
        } else {
            localOffsetNanos += (offsetNanos - localOffsetNanos) / 8;
        }
        lastSampleLocalNanos = localSampleNanos;
    }

    synchronized Long toLocalMonotonicNanos(long timelineId, long seconds, long fraction) {
        return toLocalMonotonicNanos(timelineId, seconds, fraction, 32);
    }

    /** Converts a SETRATEANCHORTIME network time whose fraction is unsigned 64.64. */
    synchronized Long toLocalMonotonicNanos64(long timelineId, long seconds, long fraction) {
        return toLocalMonotonicNanos(timelineId, seconds, fraction, 64);
    }

    private Long toLocalMonotonicNanos(long timelineId, long seconds, long fraction, int fractionBits) {
        long nowNanos = System.nanoTime();
        if (!valid || timelineId != clockIdentity
                || nowNanos - lastSampleLocalNanos > SAMPLE_MAX_AGE_NANOS
                || seconds < 0 || seconds > Long.MAX_VALUE / NANOS_PER_SECOND) {
            return null;
        }
        long fractionNanos;
        if (fractionBits == 32) {
            // RTCP PTP announce carries a 32.32 fixed-point fraction.
            fractionNanos = (fraction * NANOS_PER_SECOND) >>> 32;
        } else {
            // SETRATEANCHORTIME carries the fractional part as an unsigned
            // 64-bit value (units of 1/2^64 s). BigInteger keeps the high bit
            // correct on API 19 where long arithmetic is signed.
            byte[] bytes = new byte[8];
            for (int index = 0; index < 8; index++) {
                bytes[7 - index] = (byte) (fraction >>> (index * 8));
            }
            fractionNanos = BigInteger.valueOf(NANOS_PER_SECOND)
                    .multiply(new BigInteger(1, bytes)).shiftRight(64).longValue();
        }
        long networkNanos = seconds * NANOS_PER_SECOND;
        if (networkNanos > Long.MAX_VALUE - fractionNanos) {
            return null;
        }
        networkNanos += fractionNanos;
        if ((localOffsetNanos > 0 && networkNanos > Long.MAX_VALUE - localOffsetNanos)
                || (localOffsetNanos < 0 && networkNanos < Long.MIN_VALUE - localOffsetNanos)) {
            return null;
        }
        long localNanos = networkNanos + localOffsetNanos;
        long distance = localNanos - nowNanos;
        if (distance > 60000000000L || distance < -60000000000L) {
            return null;
        }
        return localNanos;
    }
}
