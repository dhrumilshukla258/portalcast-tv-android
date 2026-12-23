import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Runs a quick job's Gradle command (kiln.toml). When it fails while building on what an earlier job left, it is run once
 * more from scratch: a compile error that only comes from kept results is never the job's answer. kept.gradle says when
 * (the file KILN_AGAIN) and empties the kept folder. Failed tests are not run again.
 *
 * Then it shows what Kotlin's own report says of how much it compiled and why (written only after Gradle's end).
 */
class Quick {
    public static void main(String[] command) throws Exception {
        Path again = Files.createTempFile("kiln-again", "");
        Files.delete(again);
        int code = run(command, again);
        if (code != 0 && Files.deleteIfExists(again)) {
            System.out.println();
            System.out.println("==== THE ERRORS ABOVE MAY BE FALSE: that build used what an earlier job left. ONCE MORE, FROM SCRATCH: ====");
            System.out.println();
            code = run(command, again);
            System.out.println(code == 0 ? "==== From scratch it is fine: the errors before were false. ====" : "==== It fails from scratch too: the errors of this second build are real. ====");
        }
        System.exit(code);
    }

    private static int run(String[] command, Path again) throws Exception {
        Path reports = Files.createTempDirectory("kiln-kotlin");
        List<String> all = new ArrayList<>(Arrays.asList(command));
        all.add("-Pkotlin.build.report.output=file");
        all.add("-Pkotlin.build.report.file.output_dir=" + reports);
        ProcessBuilder build = new ProcessBuilder(all).inheritIO();
        build.environment().put("KILN_AGAIN", again.toString());
        int code = build.start().waitFor();
        try {
            show(reports);
        } catch (Exception e) {
            System.out.println("KOTLIN: no report, " + e);
        }
        return code;
    }

    private static void show(Path reports) throws Exception {
        List<Path> files;
        try (Stream<Path> found = Files.walk(reports)) {
            files = found.filter(Files::isRegularFile).toList();
        }
        for (Path file : files) {
            System.out.println("KOTLIN, from its report:");
            Files.readAllLines(file).stream()
                .map(String::strip)
                .filter(line -> !line.startsWith("Task '"))   // times.gradle has them
                .filter(line -> line.matches("(?i).*(: [0-9.,]+ m?s\\b|incremental|iteration|dirty|number of|fallback|daemon).*"))
                .filter(line -> !line.matches(".*: 0[.,]0[0-9]* s"))
                .distinct()
                .limit(60)
                .forEach(line -> System.out.println("  " + (line.length() > 300 ? line.substring(0, 300) + "..." : line)));
            Files.delete(file);
        }
        Files.deleteIfExists(reports);
    }
}
