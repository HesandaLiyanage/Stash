package dev.stash.api;

import dev.stash.api.error.S3Exception;
import dev.stash.api.routing.Router;
import org.eclipse.jetty.server.Request;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class SigV4 {
    private static final Pattern AUTH = Pattern.compile(
            "AWS4-HMAC-SHA256 Credential=([^/]+)/([0-9]{8})/([a-z0-9-]+)/s3/aws4_request,\\s*SignedHeaders=([a-z0-9;-]+),\\s*Signature=([a-f0-9]{64})");
    private static final Pattern PAYLOAD = Pattern.compile(
            "[0-9a-f]{64}|UNSIGNED-PAYLOAD|STREAMING-UNSIGNED-PAYLOAD-TRAILER|STREAMING-AWS4-HMAC-SHA256-PAYLOAD(-TRAILER)?");
    private static final Pattern WS = Pattern.compile("[ \\t]+");
    private static final HexFormat HEX = HexFormat.of();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'",Locale.ROOT);
    private record CachedKey(String secret, String scope, byte[] key) {}
    private static volatile CachedKey cachedKey;

    private static byte[] signingKey(String secret, String scope) throws GeneralSecurityException {
        CachedKey c = cachedKey;
        if (c != null && c.secret.equals(secret) && c.scope.equals(scope)) return c.key;
        byte[] key = ("AWS4" + secret).getBytes(UTF_8);
        for (String component : scope.split("/")) key = hmac(key, component);
        cachedKey = new CachedKey(secret, scope, key);
        return key;
    }

    private static String encode(String raw) {
        var out = new StringBuilder();
        for (byte b : Router.decode(raw).getBytes(UTF_8)) {
            int c = b&255;
            if (c>='a' && c<='z' || c>='A' && c<='Z' || c>='0' && c<='9' || "-_.~".indexOf(c)>=0)
                out.append((char)c);
            else out.append('%').append(HEX.withUpperCase().toHexDigits(b));
        }
        return out.toString();
    }

    static String query(String raw) {
        if (raw==null || raw.isEmpty()) return "";
        return Arrays.stream(raw.split("&")).map(p -> {
            String[] kv = p.split("=",2);
            return encode(kv[0])+"="+(kv.length==2 ? encode(kv[1]) : "");
        }).sorted().collect(Collectors.joining("&"));
    }

    private static byte[] hmac(byte[] key,String data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key,"HmacSHA256"));
        return mac.doFinal(data.getBytes(UTF_8));
    }

    private static S3Exception denied() {
        return new S3Exception(403,"SignatureDoesNotMatch","Request signature does not match.");
    }

    static void verify(Request request) {
        Chunks chunks = verify(request.getMethod(),request.getHttpURI(),request.getHeaders(),
                System.getenv("AWS_ACCESS_KEY_ID"),System.getenv("AWS_SECRET_ACCESS_KEY"),Instant.now());
        if (chunks!=null) request.setAttribute("stash.chunks",chunks);
    }

    static Chunks verify(String method,org.eclipse.jetty.http.HttpURI uri,org.eclipse.jetty.http.HttpFields h,
                         String access,String secret,Instant now) {
        for (String name : List.of("Authorization","x-amz-date","x-amz-content-sha256","Host")) {
            if (h.getValuesList(name).size()!=1) throw denied();
        }
        var match = AUTH.matcher(Objects.toString(h.get("Authorization"),""));
        if (!match.matches()) throw denied();
        if (!match.group(1).equals(access))
            throw new S3Exception(403,"InvalidAccessKeyId","Unknown access key.");
        var date = h.get("x-amz-date");
        var payload = h.get("x-amz-content-sha256");
        if (secret==null || secret.isEmpty() || date==null || !date.startsWith(match.group(2)) || payload==null ||
                !PAYLOAD.matcher(payload).matches()) throw denied();
        try {
            var instant = LocalDateTime.parse(date,DATE).toInstant(ZoneOffset.UTC);
            if (Duration.between(instant,now).abs().toSeconds()>900)
                throw new S3Exception(403,"RequestTimeTooSkewed","Check the request time.");
            var names = Arrays.asList(match.group(4).split(";"));
            if (!names.containsAll(List.of("host","x-amz-date")) || !new ArrayList<>(new TreeSet<>(names)).equals(names))
                throw denied();
            var headers = new StringBuilder();
            for (var name : names) {
                var values = h.getValuesList(name);
                if (values.isEmpty()) throw denied();
                headers.append(name).append(':').append(WS.matcher(String.join(",",values).trim()).replaceAll(" ")).append('\n');
            }
            var path = Arrays.stream(uri.getPath().split("/",-1)).map(SigV4::encode).collect(Collectors.joining("/"));
            String canonical = String.join("\n",method,path,query(uri.getQuery()),headers,match.group(4),payload);
            String scope = match.group(2)+"/"+match.group(3)+"/s3/aws4_request";
            String toSign = String.join("\n","AWS4-HMAC-SHA256",date,scope,
                    HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(UTF_8))));
            byte[] key = signingKey(secret, scope);
            if (!MessageDigest.isEqual(hmac(key,toSign),HEX.parseHex(match.group(5)))) throw denied();
            if (payload.startsWith("STREAMING-AWS4")) {
                return new Chunks(key,date,scope,match.group(5),payload.endsWith("-TRAILER"));
            }
            return null;
        } catch (GeneralSecurityException | DateTimeException e) {
            throw denied();
        }
    }

    public static final class Chunks {
        private final byte[] key;
        private final String prefix;
        private final MessageDigest hash;
        private final boolean trailer;
        private String previous, expected;

        Chunks(byte[] key,String date,String scope,String initial,boolean trailer) throws GeneralSecurityException {
            this.key = key;
            prefix = "\n"+date+"\n"+scope+"\n";
            previous = initial;
            hash = MessageDigest.getInstance("SHA-256");
            this.trailer = trailer;
        }
        public void begin(String header) {
            var fields = header.split(";chunk-signature=",-1);
            if (fields.length!=2) throw denied();
            expected = fields[1];
        }
        public void update(byte[] b,int off,int n) { hash.update(b,off,n); }

        public void finish() {
            String dataHash = HEX.formatHex(hash.digest());
            check("AWS4-HMAC-SHA256-PAYLOAD"+prefix+previous+"\n"+HEX.formatHex(hash.digest())+"\n"+dataHash,expected);
        }
        public void trailers(Map<String,String> fields) {
            if (!trailer) return;
            StringBuilder canonical = new StringBuilder();
            new TreeMap<>(fields).forEach((k,v) -> {
                if (!k.equals("x-amz-trailer-signature")) canonical.append(k).append(':').append(v).append('\n');
            });
            check("AWS4-HMAC-SHA256-TRAILER"+prefix+previous+"\n"+
                    HEX.formatHex(hash.digest(canonical.toString().getBytes(UTF_8))),fields.get("x-amz-trailer-signature"));
        }
        private void check(String data,String signature) {
            try {
                if (signature==null || !signature.matches("[a-f0-9]{64}") ||
                        !MessageDigest.isEqual(hmac(key,data),HEX.parseHex(signature))) throw denied();
                previous = signature;
            } catch (GeneralSecurityException e) { throw denied(); }
        }
    }
}
