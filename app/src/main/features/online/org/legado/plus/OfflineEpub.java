// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** EPUB 3 with local resources only. Keep at most one section and one decoded
 * illustration in memory. Every href below is generated from a local ordinal. */
final class OfflineEpub implements Closeable {
    private static final int MARKUP_LIMIT=1024*1024, SPINE_LIMIT=4096;
    private static final String XHTML="application/xhtml+xml";
    private final ZipOutputStream zip;
    private final Map<String,String> pictures=new HashMap<>();
    private final StringBuilder manifest=new StringBuilder(), spine=new StringBuilder();
    private final StringBuilder nav=new StringBuilder("<nav epub:type=\"toc\"><ol>");
    private final StringBuilder section=new StringBuilder(), notes=new StringBuilder();
    private int sections, noteFiles, noteId;
    int images, missing;

    OfflineEpub(OutputStream stream) throws IOException {
        zip=new ZipOutputStream(stream);
        try {
            store("mimetype","application/epub+zip".getBytes(UTF_8));
            xml("META-INF/container.xml","<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"+
                    "<rootfiles><rootfile full-path=\"book.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>");
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    @Override public void close() throws IOException { zip.close(); }

    private static Online.Problem sizeError() {
        return new Online.Problem("已超出 Kindle 的 EPUB 目录或文件限制，请改用 TXT 导出");
    }

    // Re-exporting an unchanged snapshot should not create another book ID.
    private static ZipEntry entry(String path) {
        ZipEntry e=new ZipEntry(path);
        e.setTime(946684800000L);
        return e;
    }

    private void store(String path,byte[] data) throws IOException {
        CRC32 crc=new CRC32();
        crc.update(data);
        ZipEntry e=entry(path);
        e.setMethod(ZipEntry.STORED);
        e.setSize(data.length);
        e.setCompressedSize(data.length);
        e.setCrc(crc.getValue());
        zip.putNextEntry(e);
        zip.write(data);
        zip.closeEntry();
    }

    private void xml(String path,String markup) throws IOException {
        OnlineRequest.check();
        byte[] bytes=markup.getBytes(UTF_8);
        if (bytes.length>MARKUP_LIMIT) throw sizeError();
        zip.putNextEntry(entry(path));
        zip.write(bytes);
        zip.closeEntry();
    }

    private void item(String id,String path,String type) throws IOException {
        manifest.append("<item id=\"").append(id).append("\" href=\"").append(path)
                .append("\" media-type=\"").append(type).append("\"/>");
        if (manifest.length()+spine.length()>MARKUP_LIMIT) throw sizeError();
    }

    private void html(String path,String title,StringBuilder body) throws IOException {
        xml(path,"<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\">"+
                "<head><title>"+title+"</title></head><body>"+body+"</body></html>");
        body.setLength(0);
    }

    private static void escape(StringBuilder out,String text) {
        for (int i=0; i<text.length();) {
            int cp=text.codePointAt(i);
            i+=Character.charCount(cp);
            switch(cp) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                default:
                    if (cp<32 && cp!='\n' && cp!='\r' && cp!='\t' || cp==0xfffe || cp==0xffff ||
                            cp>=0xd800 && cp<=0xdfff) cp=0xfffd;
                    out.appendCodePoint(cp);
            }
        }
    }

    private static String escaped(String text) {
        StringBuilder result=new StringBuilder();
        escape(result,text);
        return result.toString();
    }

    private void flushSection() throws IOException {
        if (section.length()==0) return;
        if (sections>=SPINE_LIMIT) throw sizeError();
        String id="c"+sections++;
        String path=id+".xhtml";
        item(id,path,XHTML);
        spine.append("<itemref idref=\"").append(id).append("\"/>");
        html(path,"正文",section);
    }

    private void paragraph(StringBuilder p) throws IOException {
        if (p.length()==0) return;
        // Three bytes per UTF-16 unit is an upper bound including escaped text.
        if (section.length()+p.length()>320*1024) flushSection();
        section.append("<p>").append(p).append("</p>");
        p.setLength(0);
    }

    private void prose(StringBuilder p,byte[] text,int from,int end) throws IOException {
        while (from<end) {
            OnlineRequest.check();
            int to=Math.min(end,from+16384);
            while (to<end && (text[to]&0xc0)==0x80) to--;
            for (int i=from; i<to; i++) if (text[i]=='\n') { to=i; break; }
            if (to>from) escape(p,new String(text,from,to-from,UTF_8));
            boolean newline=to<end && text[to]=='\n';
            if (newline || p.length()>=96*1024) paragraph(p);
            from=to+(newline?1:0);
        }
    }

    private void flushNotes() throws IOException {
        if (notes.length()==0) return;
        String path="notes-"+noteFiles+".xhtml";
        item("s"+noteFiles++,path,XHTML);
        html(path,"脚注",notes);
    }

    private String note(String marker,String text) throws IOException {
        // The online parser prepends [n] for its plain-text popup. EPUB uses
        // the link itself as label; strip only the matching generated prefix.
        String digits=marker.replaceAll("^[\\[\\]()［］〔〕]+|[\\[\\]()［］〔〕]+$","");
        String prefix="["+digits+"] ";
        if (digits.matches("[0-9]{1,5}") && text.startsWith(prefix) && text.length()>prefix.length())
            text=text.substring(prefix.length());
        String value=escaped(text);
        if (notes.length()+value.length()>256*1024) flushNotes();
        String id="n"+(++noteId);
        notes.append("<aside epub:type=\"footnote\" id=\"").append(id).append("\">")
                .append(value).append("</aside>");
        return "notes-"+noteFiles+".xhtml#"+id;
    }

    private record Raster(byte[] bytes,String extension,String type) {}

    // BMP and other formats understood by Android are not core EPUB resources.
    // Also downsample large rasters so repeated placements fit older readers.
    private static Raster raster(byte[] bytes) {
        BitmapFactory.Options options=new BitmapFactory.Options();
        options.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
        if (options.outWidth<2 || options.outHeight<2 || options.outWidth>16384 ||
                options.outHeight>16384 || (long)options.outWidth*options.outHeight>32000000) return null;
        long pixels=(long)options.outWidth*options.outHeight;
        if (pixels<=1048576) {
            if ("image/png".equals(options.outMimeType)) return new Raster(bytes,"png","image/png");
            if ("image/jpeg".equals(options.outMimeType)) return new Raster(bytes,"jpg","image/jpeg");
            if ("image/gif".equals(options.outMimeType)) return new Raster(bytes,"gif","image/gif");
        }
        options.inJustDecodeBounds=false;
        int sample=1;
        while (pixels/(sample*sample)>400000) sample*=2;
        options.inSampleSize=sample;
        Bitmap image=BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
        if (image==null) return null;
        try {
            ByteArrayOutputStream png=new ByteArrayOutputStream();
            if (image.compress(Bitmap.CompressFormat.PNG,100,png) && png.size()<=2*MARKUP_LIMIT)
                return new Raster(png.toByteArray(),"png","image/png");
            return null;
        } finally { image.recycle(); }
    }

    private String picture(OnlineArt.Image source) throws IOException {
        if (!source.ready()) return null;
        File file=new File(source.path());
        byte[] bytes, digest;
        try {
            // The queue can replace this file after inspection. Check the actual bytes we emit.
            bytes=OnlineBook.read(file,OnlineArt.IMAGE_BYTES);
            digest=TxtIndex.sha256().digest(bytes);
            if (!Arrays.equals(digest,OnlineBook.read(new File(source.path()+".sha256"),32))) return null;
        } catch (IOException gone) { return null; }
        String key=Wire.hex(digest);
        String path=pictures.get(key);
        if (path!=null) return path;
        Raster raster=raster(bytes);
        if (raster==null) return null;
        String id="i"+pictures.size();
        path=id+"."+raster.extension;
        store(path,raster.bytes);
        item(id,path,raster.type);
        pictures.put(key,path);
        return path;
    }

    void chapter(String title,byte[] body,List<OnlineExport.Insert> marks,OnlineArt.Image[] art)
            throws IOException {
        String heading=escaped(title);
        nav.append("<li><a href=\"c").append(sections).append(".xhtml\">")
                .append(heading).append("</a></li>");
        if (nav.length()>MARKUP_LIMIT) throw sizeError();
        section.append("<h1>").append(heading).append("</h1>");
        StringBuilder p=new StringBuilder();
        int start=0;
        for (OnlineExport.Insert mark:marks) {
            if (!mark.fits(body,start)) continue;
            prose(p,body,start,mark.start());
            if (mark.note()!=null) {
                String marker=new String(body,mark.start(),mark.end()-mark.start(),UTF_8);
                p.append("<a epub:type=\"noteref\" href=\"").append(note(marker,mark.note())).append("\">");
                escape(p,marker);
                p.append("</a>");
            } else {
                OnlineRequest.check();
                String path=mark.picture()<art.length?picture(art[mark.picture()]):null;
                if (path==null) { p.append("〔插图〕"); missing++; }
                else { p.append("<img src=\"").append(path).append("\" alt=\"插图\"/>"); images++; }
            }
            start=mark.end();
        }
        prose(p,body,start,body.length);
        paragraph(p);
        flushSection();
    }

    void finish(Books.Book book,String coverage) throws IOException {
        flushNotes();
        for (int i=0;i<noteFiles;i++) spine.append("<itemref idref=\"s").append(i).append("\" linear=\"no\"/>");
        if (sections+noteFiles+pictures.size()+4>16384) throw sizeError();
        html("nav.xhtml","目录",nav.append("</ol></nav>"));
        xml("book.opf","<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"id\">"+
                "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:identifier id=\"id\">urn:sha256:"+
                Wire.digest(book.id)+"</dc:identifier><dc:title>"+escaped(book.title)+"</dc:title>"+
                (book.author.isEmpty()?"":"<dc:creator>"+escaped(book.author)+"</dc:creator>")+
                "<dc:description>"+escaped(coverage)+"</dc:description><dc:language>und</dc:language>"+
                "<meta property=\"dcterms:modified\">2000-01-01T00:00:00Z</meta></metadata>"+
                "<manifest><item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>"+
                manifest+"</manifest><spine>"+spine+"</spine></package>");
    }
}
