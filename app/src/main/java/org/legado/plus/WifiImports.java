// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.legado.plus.WifiTransferServer.Body;
import org.legado.plus.WifiTransferServer.Part;
import org.legado.plus.WifiTransferServer.Rejected;

/** Route by the sender's selection, not the suffix alone (notably .txt). */
final class WifiImports {
    interface Review {
        boolean accept(Sources.Preview preview) throws IOException;
    }

    static String receive(Context app,String kind,List<Part> parts,Body body,Review review) throws IOException {
        if(kind.equals("dictionary")) return dictionary(app,parts,body);
        if(parts.size()!=1) throw new Rejected("请逐个发送书籍、字体或书源");
        Part part=parts.get(0);
        if(kind.equals("sources")) return sources(app,part,body,review);
        if(kind.equals("fonts")) {
            if(!part.name().matches("(?i).+\\.(ttf|otf|ttc)")) throw new Rejected("请选择 TTF、OTF 或 TTC 字体");
            if(part.size()>LocalFonts.LIMIT) throw new Rejected("字体不能超过 64 MiB");
            try(InputStream input=body.open(part)) {
                int id=LocalFonts.install(app,part.name(),input);
                return "字体已可用 · "+LocalFonts.name(app,id);
            } catch(Exception failed) { throw new Rejected("字体未导入，请检查字体文件和手机剩余空间"); }
        }
        if(!kind.equals("books") || !part.name().matches(".+"+Publication.SUFFIXES))
            throw new Rejected("请选择支持的电子书文件");
        try(InputStream input=body.open(part)) {
            String type=Publication.format(part.name());
            long limit=Publication.fileLimit(type);
            if(part.size()>limit) throw new Rejected(type.toUpperCase(Locale.ROOT)+
                    (limit==0xffffffffL?" 文件需小于 4 GiB":" 文件不能超过 "+(limit>>20)+" MiB"));
            Books.Book book=new Books(app).addNamed(input,part.name());
            if(book.kindle) {
                CloudShelf.membership(app,book,false);
                Sync.request(app);
            }
            return "已在书架 · "+book.title;
        } catch(Publication.Problem bad) { throw new Rejected(bad.getMessage()); }
    }

    // Parse locally without running any rules. An authenticated sender may
    // offer a file, but only the phone owner can accept or overwrite rules.
    private static String sources(Context app,Part part,Body body,Review review) throws IOException {
        if(!part.name().toLowerCase(Locale.ROOT).endsWith(".json") || part.size()>ShelfDocument.LIMIT)
            throw new Rejected("请选择不超过 16 MiB 的书源 JSON 文件");
        try(InputStream input=body.open(part)) {
            Sources catalog=Sources.load(app);
            Sources.Preview preview=catalog.preview(input);
            if(!review.accept(preview) || Thread.currentThread().isInterrupted())
                throw new Rejected("手机未确认导入，原有书源已保留");
            catalog.apply(app,preview);
            return "手机已确认书源文件";
        } catch(Rejected rejected) { throw rejected; }
        catch(Exception invalid) { throw new Rejected("书源无法导入，请检查 JSON 文件，或在手机上查看书源管理"); }
    }

    private static String dictionary(Context app,List<Part> parts,Body body) throws IOException {
        // DictionaryImport copies each component once in insertion order to
        // its own staging directory. Do not duplicate an entire dictionary.
        List<DictionaryImport.Input> inputs=new ArrayList<>();
        for(Part part:parts) {
            if(part.size()>DictionaryImport.MAX_FILE) throw new Rejected("单个词典文件不能超过 512 MiB");
            if(part.name().toLowerCase(Locale.ROOT).endsWith(".ifo") && part.size()>65536)
                throw new Rejected("词典的 .ifo 文件不能超过 64 KiB");
            inputs.add(new DictionaryImport.Input(part.name(),()->body.open(part)));
        }
        DictionaryImport selected;
        try { selected=new DictionaryImport(inputs); }
        catch(IOException invalid) { throw new Rejected(invalid.getMessage()); }
        try {
            Words.Imported result=new Words(app).install(selected,null);
            return "已导入 "+result.count()+" 条词条"+(result.skipped()==0?"":"，跳过 "+result.skipped()+" 条");
        } catch(Words.Exists existing) {
            throw new Rejected("手机中已有同名词典，请在「词典与生词本」中确认覆盖");
        } catch(IOException failed) {
            throw new Rejected("词典导入失败，请检查格式、配套文件和手机剩余空间");
        }
    }

    private WifiImports() {}
}
