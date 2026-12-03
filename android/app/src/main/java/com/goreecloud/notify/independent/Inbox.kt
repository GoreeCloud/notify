package com.goreecloud.notify.independent

// Topic-local IDs are not globally unique. Arrival order, not server clock order.
internal fun mergeInbox(previous: List<Event>, received: List<Event>): List<Event> =
    (received.asReversed() + previous).distinctBy { it.topic to it.id }.take(100)
