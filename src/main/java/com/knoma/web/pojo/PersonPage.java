package com.knoma.web.pojo;

import java.util.List;

/**
 * One page of persons. Pass {@code nextPageToken} back as {@code pageToken} to get the next page;
 * it is {@code null} on the last page.
 */
public record PersonPage(List<Person> items, String nextPageToken) {
}
