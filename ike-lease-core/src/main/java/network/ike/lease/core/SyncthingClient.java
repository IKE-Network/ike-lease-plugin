package network.ike.lease.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * The few questions the lease core puts to the Syncthing on this machine,
 * over its REST API.
 *
 * <p>Address, key and folders are read from Syncthing's own configuration
 * file, so there is nothing to set up. A machine whose Syncthing serves
 * its API over HTTPS is reached too: its certificate is signed by itself,
 * so it is compared with the certificate file beside the configuration.
 */
final class SyncthingClient {

    /** Long enough for an answer from memory, short enough for a fence. */
    private static final Duration QUICK = Duration.ofSeconds(3);

    /**
     * The limit for listing one working set. Measured on 2026-12-24 with
     * 13,600 files: 2 to 11 seconds, depending on what else Syncthing did.
     */
    private static final Duration LISTING = Duration.ofSeconds(25);

    /**
     * One folder that Syncthing keeps in step.
     *
     * @param id   Syncthing's id of the folder
     * @param path where it is on this machine
     */
    record Folder(String id, Path path) {

        /**
         * Names a directory the way Syncthing does, relative to the folder.
         *
         * @param directory a directory in the folder, or the folder itself
         * @return the relative name, empty for the folder itself
         */
        String nameOf(Path directory) {
            return path.relativize(real(directory)).toString();
        }
    }

    /**
     * How far one folder is.
     *
     * @param sequence        the number of this machine's latest change
     * @param neededFiles     files and links that another machine has in a
     *                        newer version; removals are not counted
     * @param remoteSequences for each other machine's device id, the number
     *                        of its latest change that this machine knows of
     * @param error           why Syncthing stopped the folder, or empty
     */
    record FolderStatus(long sequence, long neededFiles,
                        Map<String, Long> remoteSequences, String error) { }

    /**
     * One file as the newest version in the fleet has it.
     *
     * @param path     the path relative to the listed directory
     * @param size     the size in bytes
     * @param modified the time of the last change
     * @param link     whether it is a symbolic link, which has no size or
     *                 time to compare
     */
    record NewestFile(String path, long size, Instant modified,
                      boolean link) { }

    private final URI base;
    private final String key;
    private final List<Folder> folders;
    private final HttpClient http;

    private SyncthingClient(URI base, String key, List<Folder> folders,
                            HttpClient http) {
        this.base = base;
        this.key = key;
        this.folders = folders;
        this.http = http;
    }

    /**
     * Finds the Syncthing of a home directory.
     *
     * @param home the home directory whose configuration to read
     * @return the client, or empty when this home directory has no Syncthing
     * @throws IOException when it has one whose configuration cannot be
     *                     used, which is not the same as having none
     */
    static Optional<SyncthingClient> find(Path home) throws IOException {
        for (String place : List.of("Library/Application Support/Syncthing",
                ".local/state/syncthing", ".config/syncthing")) {
            Path config = home.resolve(place).resolve("config.xml");
            if (Files.isRegularFile(config)) {
                try {
                    return Optional.of(read(config, home));
                } catch (GeneralSecurityException | RuntimeException e) {
                    throw new IOException("Syncthing's configuration in "
                            + config + " cannot be used: " + e, e);
                }
            }
        }
        return Optional.empty();
    }

    private static SyncthingClient read(Path config, Path home)
            throws IOException, GeneralSecurityException {
        Element root = parse(config);
        Element gui = (Element) root.getElementsByTagName("gui").item(0);
        String key = text(gui, "apikey");
        String address = text(gui, "address");
        boolean tls = "true".equals(gui.getAttribute("tls"));
        int colon = address.lastIndexOf(':');
        String host = colon < 0 ? "" : address.substring(0, colon);
        if (host.isEmpty() || host.equals("0.0.0.0") || host.equals("[::]")) {
            host = "127.0.0.1";
        }
        URI base = URI.create((tls ? "https://" : "http://") + host + ":"
                + Integer.parseInt(address.substring(colon + 1)));

        List<Folder> folders = new ArrayList<>();
        NodeList nodes = root.getElementsByTagName("folder");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element folder = (Element) nodes.item(i);
            // A device's or the defaults' folder element has no id.
            if (folder.getAttribute("id").isEmpty()
                    || folder.getAttribute("path").isEmpty()) {
                continue;
            }
            String path = folder.getAttribute("path");
            if (path.equals("~") || path.startsWith("~/")) {
                path = home + path.substring(1);
            }
            folders.add(new Folder(folder.getAttribute("id"),
                    real(Path.of(path))));
        }
        HttpClient.Builder http = HttpClient.newBuilder()
                .connectTimeout(QUICK);
        if (tls) {
            http.sslContext(trustOnly(config.resolveSibling("https-cert.pem")));
        }
        return new SyncthingClient(base, key, List.copyOf(folders),
                http.build());
    }

    /**
     * Finds the folder a directory is synced by. Folders can be nested, as
     * the lease records' folder is, so the innermost one is the answer.
     *
     * @param directory a directory on this machine
     * @return the folder, or empty when the directory is in none
     */
    Optional<Folder> folderOf(Path directory) {
        Path wanted = real(directory);
        return folders.stream()
                .filter(folder -> wanted.startsWith(folder.path()))
                .max(java.util.Comparator.comparingInt(
                        folder -> folder.path().getNameCount()));
    }

    /**
     * Reads this machine's own device id.
     *
     * @return the full device id
     * @throws IOException when Syncthing does not answer
     */
    String deviceId() throws IOException {
        return string(Json.readObject(get("/rest/system/status", QUICK)),
                "myID");
    }

    /**
     * Asks whether another machine is connected now.
     *
     * @param device the other machine's device id
     * @return whether Syncthing has a connection to it
     * @throws IOException when Syncthing does not answer
     */
    boolean connected(String device) throws IOException {
        Map<?, ?> answer = Json.readObject(
                get("/rest/system/connections", QUICK));
        return answer.get("connections") instanceof Map<?, ?> all
                && all.get(device) instanceof Map<?, ?> connection
                && Boolean.TRUE.equals(connection.get("connected"));
    }

    /**
     * Reads how far a folder is.
     *
     * @param folder the folder's id
     * @return the status
     * @throws IOException when Syncthing does not answer
     */
    FolderStatus status(String folder) throws IOException {
        Map<?, ?> answer = Json.readObject(
                get("/rest/db/status?folder=" + encode(folder), QUICK));
        Map<String, Long> remote = new HashMap<>();
        if (answer.get("remoteSequence") instanceof Map<?, ?> sequences) {
            sequences.forEach((device, sequence) -> {
                if (sequence instanceof Long number) {
                    remote.put(String.valueOf(device), number);
                }
            });
        }
        return new FolderStatus(number(answer, "sequence"),
                number(answer, "needFiles") + number(answer, "needSymlinks"),
                Map.copyOf(remote), string(answer, "error"));
    }

    /**
     * Scans one directory and waits until the scan has finished. Syncthing
     * does one thing at a time in a folder, so on a busy machine this can
     * take many minutes.
     *
     * @param folder    the folder's id
     * @param directory the directory in it, empty for all of it
     * @param limit     how long to wait
     * @throws IOException when Syncthing does not answer in time or
     *                     reports that the scan failed
     */
    void scan(String folder, String directory, Duration limit)
            throws IOException {
        String query = "/rest/db/scan?folder=" + encode(folder)
                + (directory.isEmpty() ? "" : "&sub=" + encode(directory));
        send(request(query, limit)
                .POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    /**
     * Lists the newest version of every file in a directory, wherever in
     * the fleet that version is. Removed and ignored files are left out.
     *
     * @param folder    the folder's id
     * @param directory the directory in it
     * @return the files, with paths relative to the directory
     * @throws IOException when Syncthing does not answer in time
     */
    List<NewestFile> newestFiles(String folder, String directory)
            throws IOException {
        Object answer = Json.read(get("/rest/db/browse?folder="
                + encode(folder) + "&prefix=" + encode(directory), LISTING));
        List<NewestFile> files = new ArrayList<>();
        collect(answer, "", files);
        return files;
    }

    private static void collect(Object entries, String parent,
                                List<NewestFile> files) throws IOException {
        if (!(entries instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            String path = parent + string(entry, "name");
            String type = string(entry, "type");
            if (type.endsWith("DIRECTORY")) {
                collect(entry.get("children"), path + "/", files);
                continue;
            }
            files.add(new NewestFile(path, number(entry, "size"),
                    time(string(entry, "modTime")),
                    type.contains("SYMLINK")));
        }
    }

    /**
     * Asks whether this machine has an older version of one file than the
     * newest in the fleet. A file that Syncthing has never heard of is not
     * behind.
     *
     * @param folder the folder's id
     * @param file   the file's name in the folder
     * @return whether the newest version is still to come
     * @throws IOException when Syncthing does not answer
     */
    boolean behind(String folder, String file) throws IOException {
        HttpResponse<String> response = exchange(request(
                "/rest/db/file?folder=" + encode(folder) + "&file="
                        + encode(file), QUICK).GET().build());
        if (response.statusCode() == 404) {
            return false;
        }
        Map<?, ?> answer = Json.readObject(bodyOf(response));
        if (!(answer.get("global") instanceof Map<?, ?> newest)
                || Boolean.TRUE.equals(newest.get("deleted"))
                || Boolean.TRUE.equals(newest.get("invalid"))) {
            return false;
        }
        Object here = answer.get("local") instanceof Map<?, ?> local
                ? local.get("version") : null;
        return !Objects.equals(newest.get("version"), here);
    }

    // ── plumbing ────────────────────────────────────────────────────

    private String get(String query, Duration limit) throws IOException {
        return send(request(query, limit).GET().build());
    }

    private HttpRequest.Builder request(String query, Duration limit) {
        return HttpRequest.newBuilder(URI.create(base + query))
                .header("X-API-Key", key).timeout(limit);
    }

    private String send(HttpRequest request) throws IOException {
        return bodyOf(exchange(request));
    }

    private static String bodyOf(HttpResponse<String> response)
            throws IOException {
        if (response.statusCode() != 200) {
            throw new IOException("Syncthing answered "
                    + response.statusCode() + " to "
                    + response.uri().getPath() + ": "
                    + response.body().strip());
        }
        return response.body();
    }

    private HttpResponse<String> exchange(HttpRequest request)
            throws IOException {
        try {
            return http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for Syncthing", e);
        }
    }

    private static Element parse(Path config) throws IOException {
        try (InputStream in = Files.newInputStream(config)) {
            DocumentBuilderFactory factory =
                    DocumentBuilderFactory.newInstance();
            factory.setFeature(
                    "http://apache.org/xml/features/disallow-doctype-decl",
                    true);
            return factory.newDocumentBuilder().parse(in).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException(e);
        }
    }

    private static String text(Element parent, String child) {
        return parent.getElementsByTagName(child).item(0)
                .getTextContent().strip();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static long number(Map<?, ?> object, String name) {
        return object.get(name) instanceof Long number ? number : 0L;
    }

    private static String string(Map<?, ?> object, String name) {
        return object.get(name) instanceof String text ? text : "";
    }

    private static Instant time(String text) throws IOException {
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            throw new IOException("Syncthing sent an unreadable time: "
                    + text, e);
        }
    }

    /** Resolves links where the path exists, so both sides compare alike. */
    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * Trusts exactly one certificate. The host name is not compared,
     * because Syncthing's certificate names the machine and the request
     * goes to the loopback address.
     */
    private static SSLContext trustOnly(Path certificate)
            throws IOException, GeneralSecurityException {
        Certificate expected;
        try (InputStream in = Files.newInputStream(certificate)) {
            expected = CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new OneCertificate(expected)},
                new SecureRandom());
        return context;
    }

    private static final class OneCertificate
            extends X509ExtendedTrustManager {

        private final Certificate expected;

        OneCertificate(Certificate expected) {
            this.expected = expected;
        }

        private void check(X509Certificate[] chain)
                throws CertificateException {
            if (chain == null || chain.length == 0
                    || !chain[0].equals(expected)) {
                throw new CertificateException(
                        "not the certificate of this machine's Syncthing");
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type,
                                       Socket socket)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type,
                                       SSLEngine engine)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type)
                throws CertificateException {
            throw new CertificateException("no clients here");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type,
                                       Socket socket)
                throws CertificateException {
            throw new CertificateException("no clients here");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type,
                                       SSLEngine engine)
                throws CertificateException {
            throw new CertificateException("no clients here");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
