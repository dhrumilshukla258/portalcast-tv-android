import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Runs a quick job's Gradle command (kiln.toml). When it fails while building on what an earlier job left, it is run once
 * more from scratch: a compile error that only comes from kept results is never the job's answer. kept.gradle says when
 * (the file KILN_AGAIN) and empties the kept folder. Failed tests are not run again.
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
        ProcessBuilder build = new ProcessBuilder(List.of(command)).inheritIO();
        build.environment().put("KILN_AGAIN", again.toString());
        return build.start().waitFor();
    }
}
