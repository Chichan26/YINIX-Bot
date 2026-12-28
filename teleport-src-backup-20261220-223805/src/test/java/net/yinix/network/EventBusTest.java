package net.yinix.network;

import net.yinix.network.core.EventBus;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EventBusTest {
    record TestEvent(String value) {}
    record OtherEvent(int number) {}

    @Test
    void publishesToMatchingSubscribersOnly() {
        EventBus bus = new EventBus();
        AtomicReference<String> received = new AtomicReference<>();
        AtomicReference<Integer> other = new AtomicReference<>();

        bus.subscribe(TestEvent.class, e -> received.set(e.value()));
        bus.subscribe(OtherEvent.class, e -> other.set(e.number()));

        bus.publish(new TestEvent("hello"));

        assertEquals("hello", received.get());
        assertNull(other.get());
    }
}
