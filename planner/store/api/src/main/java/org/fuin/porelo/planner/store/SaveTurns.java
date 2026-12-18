package org.fuin.porelo.planner.store;

/**
 * Gives each save written while its caller waits its place among the project's saves: it comes
 * after every earlier save of what it touches, those still to be written included.
 *
 * <p>A save takes its place before it takes the lock its write needs, waits there without the lock,
 * and starts only once it has the lock: so the lock's holder never waits for a save that waits for
 * the lock.
 */
public interface SaveTurns {

    /** The turns of a store that writes each save whole on its call: nobody waits. */
    SaveTurns NONE =
            names ->
                    new Turn() {
                        @Override
                        public void await() {}

                        @Override
                        public boolean start(final SaveOrder.Names now) {
                            return true;
                        }

                        @Override
                        public void pause() {}

                        @Override
                        public void close() {}
                    };

    /**
     * Gives a save the place behind every save that came before.
     *
     * @param names what it touches, as far as its caller's request tells
     * @return its turn, which the caller closes when the save has ended
     * @throws StoreException.Busy when no save is taken any more
     */
    Turn admit(SaveOrder.Names names);

    /** One save's turn, of the thread that was given it. */
    interface Turn extends AutoCloseable {

        /**
         * Waits until nothing holds the save back; called without the lock its write needs.
         *
         * @throws StoreException.Busy when the save waited as long as a caller may; it has left
         */
        void await();

        /**
         * Starts the save if nothing holds it back, judged on its names as they are now; called
         * with the lock its write needs, and never waits.
         *
         * @param names what it touches now
         * @return whether it runs; if not, the caller gives the lock back and waits again
         * @throws StoreException.Busy when the save waited as long as a caller may; it has left
         */
        boolean start(SaveOrder.Names names);

        /** Stops the running save before the lock is given back; it keeps its place. */
        void pause();

        /** Ends the save: those behind it go on. */
        @Override
        void close();
    }
}
