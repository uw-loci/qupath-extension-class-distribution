package qupath.ext.classdistribution.ui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PollGateTest {

    @Test
    void theFirstRequestStartsAtOnce() {
        PollGate gate = new PollGate();

        assertTrue(gate.requestStart());
        assertTrue(gate.isRunning());
    }

    @Test
    void aPollThatEndsWithNothingAskedForDoesNotRestart() {
        PollGate gate = new PollGate();
        gate.requestStart();

        assertFalse(gate.finished());
        assertFalse(gate.isRunning());
    }

    @Test
    void aRequestDuringAPollIsNotLostItRestartsWhenThePollEnds() {
        PollGate gate = new PollGate();
        gate.requestStart();

        assertFalse(gate.requestStart(), "a second poll must not run beside the first");
        assertTrue(gate.finished(), "the project changed during the poll, so a new poll is owed");
        assertTrue(gate.requestStart(), "and that new poll starts");
    }

    @Test
    void oneRestartCoversSeveralRequests() {
        PollGate gate = new PollGate();
        gate.requestStart();
        gate.requestStart();
        gate.requestStart();

        assertTrue(gate.finished());
        gate.requestStart();
        assertFalse(gate.finished(), "the restart was consumed");
    }

    @Test
    void resetForgetsAnOwedRestart() {
        PollGate gate = new PollGate();
        gate.requestStart();
        gate.requestStart();
        gate.reset();

        assertFalse(gate.isRunning());
        assertTrue(gate.requestStart());
        assertFalse(gate.finished());
    }
}
