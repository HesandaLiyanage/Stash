package dev.stash.api.actions;

import dev.stash.api.body.ClientStreams;
import dev.stash.api.error.S3Exception;
import dev.stash.api.routing.S3Request;
import dev.stash.api.upload.UploadRequest;
import dev.stash.api.xml.Xml;
import dev.stash.cluster.Coordinator;
import dev.stash.storage.*;
import dev.stash.storage.error.StorageException;
import java.io.*;
import java.security.*;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.w3c.dom.Element;

public record Multipart(Coordinator store) {
    public void handle(S3Request s,Request request,Response response,Callback cb) throws IOException {
        ObjectKey.validate(s.key());
        String bucket = s.bucket();
        String id = s.query().getOrDefault("uploadId",UUID.randomUUID().toString());
        if (!id.matches("[a-f0-9-]{36}")) throw missing();
        String prefix = "\0"+HexFormat.of().formatHex(md5().digest(s.key().getBytes(java.nio.charset.StandardCharsets.UTF_8)))+"/"+id+"/";
        var xml = new StringBuilder();
        Xml.element(xml,"Bucket",bucket);
        Xml.element(xml,"Key",s.key());
        var headers = request.getHeaders();
        if (s.action()==dev.stash.api.routing.Action.CREATE_MULTIPART) {
            var type = Objects.toString(headers.get("Content-Type"),"application/octet-stream");
            store.put(bucket,prefix,type,InputStream.nullInputStream(),ObjectActions.metadata(headers),null,"");
            Xml.element(xml,"UploadId",id);
            reply("InitiateMultipartUploadResult",xml,response,cb);
            return;
        }
        ObjectMeta marker;
        try {
            marker = store.head(bucket,prefix);
        } catch (StorageException e) {
            throw missing();
        }
        if (s.action()==dev.stash.api.routing.Action.UPLOAD_PART) {
            int part = number(s.query().get("partNumber"));
            var upload = UploadRequest.from(headers);
            var source = upload.body(ClientStreams.watch(Content.Source.asInputStream(request)),request);
            var checksum = upload.checksum()==null ? null : upload.checksum().newHasher();
            var body = new FilterInputStream(source) {
                @Override public int read(byte[] b,int off,int len) throws IOException {
                    int n = super.read(b,off,len);
                    if (n>0 && checksum!=null) checksum.update(b,off,n);
                    return n;
                }
            };
            var m = store.put(bucket,prefix+part,"application/octet-stream",body);
            response.getHeaders().put("ETag","\""+m.etag()+"\"");
            if (checksum!=null) response.getHeaders().put(upload.checksum().header(),
                    Base64.getEncoder().encodeToString(checksum.finish()));
            cb.succeeded();
            return;
        }
        var available = new TreeMap<Integer,ObjectMeta>();
        for (var m : store.listObjects(bucket,prefix))
            if (!m.key().equals(prefix)) available.put(number(m.key().substring(prefix.length())),m);
        switch (s.action()) {
            case LIST_PARTS -> {
                Xml.element(xml,"UploadId",id);
                for (var e : available.entrySet()) {
                    xml.append("<Part>");
                    Xml.element(xml,"PartNumber",e.getKey());
                    Xml.element(xml,"Size",e.getValue().size());
                    Xml.element(xml,"ETag","\""+e.getValue().etag()+"\"");
                    xml.append("</Part>");
                }
                reply("ListPartsResult",xml,response,cb);
                return;
            }
            case COMPLETE_MULTIPART -> {
                var input = UploadRequest.from(headers).body(ClientStreams.watch(Content.Source.asInputStream(request)),request);
                var selected = parse(input,available);
                var hash = md5();
                var sizes = new StringJoiner(",");
                for (var part : selected) {
                    hash.update(HexFormat.of().parseHex(part.etag()));
                    sizes.add(""+part.size());
                }
                String tag = HexFormat.of().formatHex(hash.digest())+"-"+selected.size();
                try (var parts = new Parts(bucket,selected.iterator())) {
                    store.put(bucket,s.key(),marker.contentType(),parts,marker.headers(),tag,sizes.toString());
                }
                Xml.element(xml,"ETag","\""+tag+"\"");
            }
            case ABORT_MULTIPART -> response.setStatus(204);
            default -> throw new IllegalStateException();
        }
        store.delete(bucket,prefix);
        for (var part : available.values()) store.delete(bucket,part.key());
        if (response.getStatus()==204) cb.succeeded();
        else reply("CompleteMultipartUploadResult",xml,response,cb);
    }

    private static List<ObjectMeta> parse(InputStream in,Map<Integer,ObjectMeta> available) throws IOException {
        var bytes = in.readNBytes(4*1024*1024+1);
        if (bytes.length>4*1024*1024) throw invalid();
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING,true);
            var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
            var elements = doc.getElementsByTagName("Part");
            if (elements.getLength()==0 || elements.getLength()>10000) throw invalid();
            var selected = new ArrayList<ObjectMeta>();
            int previous = 0;
            for (int i=0;i<elements.getLength();i++) {
                var element = (Element)elements.item(i);
                int number = number(element.getElementsByTagName("PartNumber").item(0).getTextContent());
                if (number<=previous) throw new S3Exception(400,"InvalidPartOrder","Expected ascending parts.");
                previous = number;
                var part = available.get(number);
                var etag = element.getElementsByTagName("ETag").item(0).getTextContent().replace("\"","");
                if (part==null || !part.etag().equals(etag)) throw invalid();
                if (part.size()<(5<<20) && i+1<elements.getLength())
                    throw new S3Exception(400,"EntityTooSmall","Part too small.");
                selected.add(part);
            }
            return selected;
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException | NullPointerException e) {
            throw new S3Exception(400,"MalformedXML","Invalid completion document.");
        }
    }

    private final class Parts extends InputStream {
        final Iterator<ObjectMeta> parts;
        final String bucket;
        InputStream current = InputStream.nullInputStream();
        Parts(String bucket,Iterator<ObjectMeta> parts) { this.bucket=bucket; this.parts=parts; }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one,0,1)<0 ? -1 : one[0]&255;
        }
        @Override public int read(byte[] b,int off,int len) throws IOException {
            while (true) {
                int n = current.read(b,off,len);
                if (n>=0 || !parts.hasNext()) return n;
                current.close();
                var expected = parts.next();
                var next = store.get(bucket,expected.key());
                current = next.body();
                if (!next.meta().equals(expected)) throw invalid();
            }
        }
        @Override public void close() throws IOException { current.close(); }
    }

    private static int number(String raw) {
        if (!raw.matches("[1-9][0-9]{0,4}") || Integer.parseInt(raw)>10000) throw invalid();
        return Integer.parseInt(raw);
    }
    private static S3Exception missing() { return new S3Exception(404,"NoSuchUpload","Upload missing."); }
    private static S3Exception invalid() { return new S3Exception(400,"InvalidPart","Check part number and ETag."); }
    private static MessageDigest md5() {
        try { return MessageDigest.getInstance("MD5"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static void reply(String name,StringBuilder xml,Response response,Callback cb) {
        response.getHeaders().put("Content-Type","application/xml");
        Content.Sink.write(response,true,Xml.HEADER+"<"+name+" xmlns=\""+Xml.S3_NAMESPACE+"\">"+xml+"</"+name+">",cb);
    }
}
