package org.cosinus.launchertv.airplay.protocol;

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
        if (senderPtpNanos < 0) {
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

    synchronized Long toLocalMonotonicNanos(long timelineId, long seconds, long fraction) {
        long nowNanos = System.nanoTime();
        if (!valid || timelineId != clockIdentity
                || nowNanos - lastSampleLocalNanos > SAMPLE_MAX_AGE_NANOS
                || seconds < 0 || seconds > Long.MAX_VALUE / NANOS_PER_SECOND) {
            return null;
        }
        // AirPlay carries the fractional seconds as an unsigned 32.32 value.
        // The product stays below Long.MAX_VALUE (2^32 * 1e9), so keep the
        // conversion integer-only on API 19 and avoid losing the low bits.
        long fractionNanos = (fraction * NANOS_PER_SECOND) >>> 32;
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
