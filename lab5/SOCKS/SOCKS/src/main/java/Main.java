import java.nio.file.Path;

public class Main {

    private static final String ARG_LOG_PREFIX = "--log=";
    private static final String ARG_LOGFILE_PREFIX = "--logfile=";
    private static final String ARG_AUTH_PREFIX = "--auth=";
    private static final String AUTH_SEPARATOR = ":";
    private static final String BAD_AUTH_MSG = "Bad auth format. Use --auth=user:pass";
    private static final String USAGE_MSG =
            "Usage: java socks5.Main <port> [dnsResolverIPv4:port] [--auth=user:pass] [--log=LEVEL]";
    private static final String START_MSG = "starting SOCKS5 proxy port=%d dns=%s auth=%s";
    private static final String SYSTEM_DNS_LABEL = "<system>";
    private static final String NO_AUTH_LABEL = "<none>";

    public static void main(String[] args) throws Exception {
        Integer port = null;
        String dnsSpec = null;
        Log.Level level = Log.Level.INFO;
        Path logFile = null;
        String authUser = null;
        String authPass = null;

        for (String a : args) {
            if (a.startsWith(ARG_LOG_PREFIX)) {
                level = Log.Level.valueOf(a.substring(ARG_LOG_PREFIX.length()).toUpperCase());
            } else if (a.startsWith(ARG_LOGFILE_PREFIX)) {
                logFile = Path.of(a.substring(ARG_LOGFILE_PREFIX.length()));
            } else if (a.startsWith(ARG_AUTH_PREFIX)) {
                String authStr = a.substring(ARG_AUTH_PREFIX.length());
                int idx = authStr.indexOf(AUTH_SEPARATOR);
                if (idx > 0) {
                    authUser = authStr.substring(0, idx);
                    authPass = authStr.substring(idx + 1);
                } else {
                    System.err.println(BAD_AUTH_MSG);
                    System.exit(1);
                }
            } else if (port == null) {
                port = Integer.parseInt(a);
            } else if (dnsSpec == null) {
                dnsSpec = a;
            } else {
                usage();
            }
        }
        if (port == null) usage();

        Log.init(level, logFile);
        Log.info(START_MSG,
                port,
                dnsSpec == null ? SYSTEM_DNS_LABEL : dnsSpec,
                authUser == null ? NO_AUTH_LABEL : authUser);

        try {
            new SocksProxy(port, dnsSpec, authUser, authPass).run();
        } finally {
            Log.flushAndClose();
        }
    }

    private static void usage() {
        System.err.println(USAGE_MSG);
        System.exit(1);
    }
}