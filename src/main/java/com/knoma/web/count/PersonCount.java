package com.knoma.web.count;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Instant;

/** The number of persons as of a moment in time. */
public record PersonCount(long count, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant asOf) {
}
