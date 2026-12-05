package io.maurizio.hyperdesktop;

/**
 * Standalone regression test for the package-private production helper
 * {@code io.maurizio.hyperdesktop.ExternalDisplayTracker}.
 *
 * Contract under test (production, implemented separately, do not edit here):
 * <pre>
 *   package-private final class ExternalDisplayTracker {
 *       void add(int id, Object owner);   // id &lt;= 0 -&gt; ignored
 *       void remove(Object owner);        // unknown / already-removed owner -&gt; no-op
 *       int  activeId();                  // -1 when no display is tracked
 *   }
 * </pre>
 * Behavioural rules asserted below:
 * <ul>
 *   <li>the first positive id becomes active and stays active until it is removed;</li>
 *   <li>adding other displays never changes the active id;</li>
 *   <li>when the active display is removed, the active role hands off to a remaining one;</li>
 *   <li>the very last disconnect produces exactly one transition to -1, later removals are no-ops;</li>
 *   <li>re-using an id with a new owner keeps the id active and turns the old owner's
 *       (possibly delayed) removal into a no-op;</li>
 *   <li>duplicate events for the same (id, owner) pair are ignored;</li>
 *   <li>invalid ids (&lt;= 0) and unknown owner objects never change state.</li>
 * </ul>
 *
 * No dependencies, no JUnit, no Android: plain JDK 17, executable via {@code main}.
 * Run:
 * <pre>
 *   javac -d build\edt-tests ^
 *       app\src\main\java\io\maurizio\hyperdesktop\ExternalDisplayTracker.java ^
 *       tests\ExternalDisplayTrackerTest.java
 *   java -cp build\edt-tests io.maurizio.hyperdesktop.ExternalDisplayTrackerTest
 * </pre>
 * (POSIX shell: same two commands, path separators "/" and continuation "\".)
 * Exit code 0 = all assertions passed, 1 = failure (AssertionError / Exception printed).
 * Nothing outside the JDK is required and no network access is performed.
 */
public final class ExternalDisplayTrackerTest {

    private static int checks;

    public static void main(String[] args) {
        singleDisplay();
        invalidIdsOnly();
        invalidIdDoesNotStealActive();
        duplicateEventsIgnored();
        nonActiveRemovalKeepsActive();
        stableWhileOthersComeAndGo();
        handoffChainAndExactlyOneFinalDisconnect();
        unknownOwnerIsNoOp();
        ownerIdentityNotEqualsOverridden();
        idReuseMakesOldOwnerRemovalNoOp();
        idReuseOfNonActiveId();
        idReuseAfterRemoval();
        reactivationAfterFullDrain();

        System.out.println("ExternalDisplayTrackerTest: " + checks + " assertions passed");
    }

    // ---------------------------------------------------------------- cases

    /** No display at all: the tracker reports the absent sentinel. */
    private static void singleDisplay() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        expect("empty tracker reports -1", -1, t.activeId());

        Object screen = new Object();
        t.add(3, screen);
        expect("single display becomes active", 3, t.activeId());

        t.remove(screen);
        expect("single display removal clears active", -1, t.activeId());
    }

    /** Non-positive ids are not displays and must never become active. */
    private static void invalidIdsOnly() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object owner = new Object();

        t.add(0, owner);
        expect("id 0 ignored", -1, t.activeId());

        t.add(-7, new Object());
        expect("negative id ignored", -1, t.activeId());

        t.add(Integer.MIN_VALUE, new Object());
        expect("Integer.MIN_VALUE ignored", -1, t.activeId());

        t.remove(owner);
        expect("removing owner of an ignored id is a no-op", -1, t.activeId());
    }

    /** An invalid id must not disturb an already active display. */
    private static void invalidIdDoesNotStealActive() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object real = new Object();
        t.add(7, real);
        expect("valid id active", 7, t.activeId());

        t.add(0, new Object());
        t.add(-1, new Object());
        expect("invalid ids do not steal the active role", 7, t.activeId());

        t.remove(real);
        expect("valid display still removes correctly", -1, t.activeId());
    }

    /** Repeated add of the same (id, owner) is a single registration. */
    private static void duplicateEventsIgnored() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object a = new Object();

        t.add(3, a);
        t.add(3, a);
        t.add(3, a);
        expect("duplicate adds keep the id active", 3, t.activeId());

        t.remove(a);
        expect("one removal clears all duplicates", -1, t.activeId());

        t.remove(a);  // duplicate disconnect
        expect("second disconnect is a no-op", -1, t.activeId());
    }

    /** Removing a display that is not active leaves the active id untouched. */
    private static void nonActiveRemovalKeepsActive() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object first = new Object();
        Object second = new Object();

        t.add(1, first);
        t.add(2, second);
        expect("first display active", 1, t.activeId());

        t.remove(second);
        expect("removing the non-active display keeps active", 1, t.activeId());

        t.remove(first);
        expect("removing the active display after that clears", -1, t.activeId());
    }

    /** The active display survives any number of other connect/disconnect cycles. */
    private static void stableWhileOthersComeAndGo() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object active = new Object();
        t.add(1, active);
        expect("first display active", 1, t.activeId());

        for (int id = 2; id <= 6; id++) {
            Object other = new Object();
            t.add(id, other);
            expect("adding id " + id + " keeps active 1", 1, t.activeId());
            t.remove(other);
            expect("removing id " + id + " keeps active 1", 1, t.activeId());
        }

        // a display that was removed and reconnects still does not take over
        Object again = new Object();
        t.add(9, again);
        expect("later display keeps active 1", 1, t.activeId());
        t.remove(again);
        expect("removing later display keeps active 1", 1, t.activeId());

        t.remove(active);
        expect("final removal clears active", -1, t.activeId());
    }

    /** Hand-off walks the remaining displays and ends with exactly one -1 transition. */
    private static void handoffChainAndExactlyOneFinalDisconnect() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object a = new Object();
        Object b = new Object();
        Object c = new Object();

        t.add(1, a);
        t.add(2, b);
        t.add(3, c);
        expect("first display active", 1, t.activeId());

        t.remove(a);
        int afterFirst = t.activeId();
        check("hand-off after removing the active display picks a remaining display",
                afterFirst == 2 || afterFirst == 3);

        if (afterFirst == 2) {
            t.remove(b);
            expect("hand-off to the last remaining display", 3, t.activeId());
            t.remove(c);
        } else {
            t.remove(c);
            expect("hand-off to the last remaining display", 2, t.activeId());
            t.remove(b);
        }
        expect("exactly one final disconnect results in -1", -1, t.activeId());

        t.remove(c);
        t.remove(b);
        t.remove(a);
        expect("removals after the final disconnect are no-ops", -1, t.activeId());

        Object late = new Object();
        t.add(4, late);
        expect("tracker still usable after being drained", 4, t.activeId());
        t.remove(late);
        expect("drained again", -1, t.activeId());
    }

    /** Owners that were never registered cannot remove anything. */
    private static void unknownOwnerIsNoOp() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object known = new Object();

        t.remove(new Object());
        expect("removing an unknown owner on an empty tracker is harmless", -1, t.activeId());

        t.add(5, known);
        t.remove(new Object());
        expect("removing an unknown owner keeps the active display", 5, t.activeId());

        t.remove(known);
        expect("known owner still removes", -1, t.activeId());

        t.remove(known);
        expect("removing the already removed owner is a no-op", -1, t.activeId());
    }

    /** Identity based bookkeeping: equal-but-distinct owners must not collide. */
    private static void ownerIdentityNotEqualsOverridden() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        EqualOwner x = new EqualOwner("same");
        EqualOwner y = new EqualOwner("same");
        check("test fixtures are equals()-equal but distinct", x.equals(y) && x != y);

        t.add(1, x);
        t.add(2, y);
        expect("first display active", 1, t.activeId());

        t.remove(y);
        expect("removing an equals()-equal but different owner keeps active 1", 1, t.activeId());

        t.remove(x);
        expect("real owner removal clears", -1, t.activeId());
    }

    /** Re-plugging the same display id with a new owner: the delayed old removal is stale. */
    private static void idReuseMakesOldOwnerRemovalNoOp() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object oldOwner = new Object();
        Object newOwner = new Object();

        t.add(5, oldOwner);
        expect("display active", 5, t.activeId());

        t.add(5, newOwner);            // replug: same physical id, fresh owner token
        expect("re-adding the same id with a new owner keeps it active", 5, t.activeId());

        t.remove(oldOwner);            // delayed disconnects from the previous plug
        expect("delayed removal of the stale owner is a no-op", 5, t.activeId());

        t.remove(newOwner);
        expect("current owner removal clears the display", -1, t.activeId());

        t.remove(oldOwner);            // even later stale removal
        expect("late stale removal never resurrects or re-clears state", -1, t.activeId());
    }

    /** Id reuse for a display that is not the active one keeps the active display. */
    private static void idReuseOfNonActiveId() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object first = new Object();
        Object oldOwner = new Object();
        Object newOwner = new Object();

        t.add(1, first);
        t.add(7, oldOwner);
        expect("first display active", 1, t.activeId());

        t.add(7, newOwner);
        expect("re-adding a non-active id keeps the active display", 1, t.activeId());

        t.remove(oldOwner);
        expect("stale removal of the reused non-active id is a no-op", 1, t.activeId());

        t.remove(first);
        int afterFirst = t.activeId();
        expect("hand-off lands on the reused display", 7, afterFirst);

        t.remove(newOwner);
        expect("current owner of the reused id clears it", -1, t.activeId());
    }

    /** An id may become active again only after everything was removed. */
    private static void idReuseAfterRemoval() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object a = new Object();
        Object b = new Object();

        t.add(2, a);
        t.remove(a);
        expect("cleared after removal", -1, t.activeId());

        t.add(2, b);
        expect("same id can be tracked again by a new owner", 2, t.activeId());

        t.remove(a);
        expect("the previous owner of the same id stays inert", 2, t.activeId());

        t.remove(b);
        expect("new owner clears it", -1, t.activeId());
    }

    /** After a full drain the next connected display becomes active. */
    private static void reactivationAfterFullDrain() {
        ExternalDisplayTracker t = new ExternalDisplayTracker();
        Object a = new Object();
        t.add(1, a);
        t.remove(a);
        expect("drained", -1, t.activeId());

        Object b = new Object();
        t.add(9, b);
        expect("next connection becomes active", 9, t.activeId());

        Object c = new Object();
        t.add(4, c);
        expect("subsequent connection does not steal it", 9, t.activeId());

        t.remove(c);
        t.remove(b);
        expect("drained again", -1, t.activeId());
    }

    // ------------------------------------------------------------- helpers

    private static void check(String what, boolean condition) {
        checks++;
        if (!condition) {
            throw new AssertionError("FAILED: " + what);
        }
    }

    private static void expect(String what, int expected, int actual) {
        checks++;
        if (expected != actual) {
            throw new AssertionError(
                    "FAILED: " + what + " - expected activeId()=" + expected + " but was " + actual);
        }
    }

    /** Owner fixture with value based equals(), to prove the tracker uses identity. */
    private static final class EqualOwner {
        private final String value;

        EqualOwner(String value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof EqualOwner && value.equals(((EqualOwner) o).value);
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @Override
        public String toString() {
            return "EqualOwner(" + value + ")";
        }
    }
}
