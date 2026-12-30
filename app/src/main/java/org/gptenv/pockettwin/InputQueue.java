package org.gptenv.pockettwin;

import java.util.ArrayDeque;

/** Ordered background writes. Discard superseded movement, never a press or release. */
final class InputQueue implements AutoCloseable {
    interface Task { void run(); }
    private static final class Item {
        final int group;
        final Task task;
        Item(int group,Task task) { this.group=group; this.task=task; }
    }
    private final ArrayDeque<Item> queue = new ArrayDeque<>();
    private final Thread worker;
    private boolean closed;

    InputQueue(String name) {
        worker = new Thread(this::loop,name);
        worker.setDaemon(true);
        worker.start();
    }
    private void loop() {
        while (true) {
            Item item;
            synchronized (this) {
                while (!closed && queue.isEmpty()) {
                    try { wait(); } catch (InterruptedException e) { return; }
                }
                if (closed) return;
                item = queue.removeFirst();
            }
            item.task.run();
        }
    }
    // group zero is always a barrier, e.g. a new finger, a key or release.
    synchronized boolean offer(int group,Task task) {
        if (closed) return false;
        if (group != 0 && !queue.isEmpty() && queue.peekLast().group == group)
            queue.removeLast();
        if (queue.size() >= 128) return false;
        queue.addLast(new Item(group,task));
        notifyAll();
        return true;
    }
    synchronized void clear() { queue.clear(); }
    @Override public synchronized void close() {
        closed = true;
        queue.clear();
        notifyAll();
    }
}
