package dev.autoui.logistics.media;

public enum MediaTransferStatus {
    MOVED(5), EMPTY(1), BLOCKED(3), REJECTED(2), UNAVAILABLE(0), THRESHOLD_MET(4);

    private final int priority;

    MediaTransferStatus(int priority) {
        this.priority = priority;
    }

    /** Combines candidate outcomes independently of scan order. */
    public static MediaTransferStatus merge(MediaTransferStatus first, MediaTransferStatus second) {
        return first.priority >= second.priority ? first : second;
    }
}
