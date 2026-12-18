package qupath.ext.classdistribution.ui;

/**
 * Decides when a project poll may start while another may still be running.
 * Used from the JavaFX thread only.
 */
final class PollGate {

    private boolean running;
    private boolean restartOwed;

    /**
     * Ask to start a poll.
     *
     * @return true when the caller starts one now; false when one is running, in which case
     *         the caller cancels it and {@link #finished()} will ask for the new one
     */
    boolean requestStart() {
        if (running) {
            restartOwed = true;
            return false;
        }
        running = true;
        return true;
    }

    /**
     * Record that the running poll ended.
     *
     * @return true when a start was asked for while it ran, so the caller starts again
     */
    boolean finished() {
        running = false;
        boolean restart = restartOwed;
        restartOwed = false;
        return restart;
    }

    /**
     * @return true while a poll is running
     */
    boolean isRunning() {
        return running;
    }

    /**
     * Forget everything, for a window that closed.
     */
    void reset() {
        running = false;
        restartOwed = false;
    }
}
