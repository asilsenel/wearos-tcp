package dev.wearos.communication.session;

import dev.wearos.communication.MessageEnvelope;
import java.util.Iterator;
import java.util.LinkedHashSet;

/** Session-scoped, guarded by SessionManager's gate. Keep the newest IDs across handovers. */
final class ReceiveWindow {
    private final int capacity;
    private final LinkedHashSet<String> ids = new LinkedHashSet<>();
    private long highest = -1;

    ReceiveWindow(int capacity) { this.capacity = capacity; }

    long highestSequence() { return highest; }

    boolean accept(MessageEnvelope message) {
        if (message.getSequence() <= highest || !ids.add(message.getMessageId())) return false;
        if (ids.size() > capacity) {
            Iterator<String> oldest = ids.iterator();
            oldest.next();
            oldest.remove();
        }
        highest = message.getSequence();
        return true;
    }
}
