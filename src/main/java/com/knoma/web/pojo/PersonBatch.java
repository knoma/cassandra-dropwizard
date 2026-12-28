package com.knoma.web.pojo;

import java.util.List;
import java.util.UUID;

/** Result of a batch lookup: the persons found, in the order requested, and the ids that don't exist. */
public record PersonBatch(List<Person> items, List<UUID> missing) {
}
