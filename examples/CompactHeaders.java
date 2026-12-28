import com.knoma.web.pojo.Person;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Shows what -XX:+UseCompactObjectHeaders (JEP 519, product feature in JDK 25) saves on this app's own objects.
 * It builds a list of Person rows, the shape a /person/all page or an import holds in memory, and prints the
 * heap they take. Run it twice from the repo root after ./gradlew shadowJar:
 *
 *   java -XX:-UseCompactObjectHeaders -cp build/libs/cassandra-dropwizard-all.jar examples/CompactHeaders.java
 *   java -XX:+UseCompactObjectHeaders -cp build/libs/cassandra-dropwizard-all.jar examples/CompactHeaders.java
 *
 * Each Person is 5 objects (record, UUID, 3 Strings) plus 3 byte[] values; every object's header drops from
 * 12 to 8 bytes, and the smaller headers often let a whole object fit in fewer 8-byte slots.
 */
public class CompactHeaders {
    private static final int COUNT = 1_000_000;

    public static void main(String[] args) {
        long before = usedHeapAfterGc();
        List<Person> persons = new ArrayList<>(COUNT);
        for (int i = 0; i < COUNT; i++) {
            UUID id = UUID.randomUUID();
            persons.add(new Person(id, "First" + i, "Last" + i, "user" + i + "@example.com"));
        }
        long after = usedHeapAfterGc();
        boolean compact = ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XX:+UseCompactObjectHeaders");
        System.out.printf("UseCompactObjectHeaders=%s: %,d persons use %,d MB, %d bytes each%n",
                compact, persons.size(), (after - before) / (1024 * 1024), (after - before) / persons.size());
    }

    private static long usedHeapAfterGc() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }
}
