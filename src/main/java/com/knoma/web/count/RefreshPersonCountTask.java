package com.knoma.web.count;

import io.dropwizard.servlets.tasks.Task;
import com.google.inject.Inject;

import java.io.PrintWriter;
import java.util.List;
import java.util.Map;

/** Admin task: {@code POST /tasks/refresh-person-count} on the admin port recounts now instead of waiting. */
public class RefreshPersonCountTask extends Task {

    private final PersonCountMonitor monitor;

    @Inject
    public RefreshPersonCountTask(PersonCountMonitor monitor) {
        super("refresh-person-count");
        this.monitor = monitor;
    }

    @Override
    public void execute(Map<String, List<String>> parameters, PrintWriter output) {
        PersonCount count = monitor.refresh().toCompletableFuture().join();
        output.println("count=" + count.count() + " asOf=" + count.asOf());
    }
}
