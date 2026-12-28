// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/** A temporary read grant to the installer for one verified, content-addressed APK. */
public final class UpdateProvider extends ContentProvider {
    static final String MIME="application/vnd.android.package-archive";
    static Uri uri(Context context,File apk) {
        return new Uri.Builder().scheme("content").authority(context.getPackageName()+".updates")
                .appendPath(apk.getName()).build();
    }
    private File resolve(Uri u) {
        String name=u.getLastPathSegment();
        if(name==null||!name.matches("[0-9a-f]{64}\\.apk")) throw new IllegalArgumentException();
        File file=new File(AppUpdate.directory(getContext()),name);
        if(!uri(getContext(),file).equals(u)) throw new IllegalArgumentException();
        return file;
    }
    @Override public boolean onCreate(){ return true; }
    @Override public String getType(Uri uri){ resolve(uri); return MIME; }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {
        if(!"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(resolve(uri),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri,String[] columns,String filter,String[] args,String order) {
        File file=resolve(uri);
        if(columns==null) columns=new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
        MatrixCursor cursor=new MatrixCursor(columns,1);
        if(file.isFile()) {
            MatrixCursor.RowBuilder row=cursor.newRow();
            for(String column:columns) {
                if(OpenableColumns.DISPLAY_NAME.equals(column)) row.add("Legado-plus.apk");
                else if(OpenableColumns.SIZE.equals(column)) row.add(file.length());
                else row.add(null);
            }
        }
        return cursor;
    }
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}
