package dev.plump.emulator;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Debug disposable SAF test provider. Serves only a named test input staged
 * by the harness, never enumerates app-private files or game data. */
public final class E4NTestDocuments extends DocumentsProvider {
    private static final String ROOT="root",SLOW="slow",FAIL="fail";
    private static final String[] ROOTS={Root.COLUMN_ROOT_ID,Root.COLUMN_DOCUMENT_ID,Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS,Root.COLUMN_MIME_TYPES};
    private static final String[] DOCS={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,Document.COLUMN_FLAGS,Document.COLUMN_SIZE};
    @Override public boolean onCreate(){return true;}
    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor c=new MatrixCursor(projection==null?ROOTS:projection);
        c.newRow().add(Root.COLUMN_ROOT_ID,ROOT).add(Root.COLUMN_DOCUMENT_ID,ROOT)
                .add(Root.COLUMN_TITLE,"Plump E4N test").add(Root.COLUMN_FLAGS,Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_MIME_TYPES,"application/octet-stream");
        return c;
    }
    private void row(MatrixCursor c,String id)throws FileNotFoundException {
        if(!ROOT.equals(id)&&!SLOW.equals(id)&&!FAIL.equals(id))throw new FileNotFoundException();
        c.newRow().add(Document.COLUMN_DOCUMENT_ID,id)
                .add(Document.COLUMN_DISPLAY_NAME,ROOT.equals(id)?"Plump E4N test":SLOW.equals(id)?"slow-import.nds":"failed-import.nds")
                .add(Document.COLUMN_MIME_TYPE,ROOT.equals(id)?Document.MIME_TYPE_DIR:"application/octet-stream")
                .add(Document.COLUMN_FLAGS,0).add(Document.COLUMN_SIZE,null);
    }
    @Override public Cursor queryDocument(String id,String[] projection)throws FileNotFoundException {
        MatrixCursor c=new MatrixCursor(projection==null?DOCS:projection);row(c,id);return c;
    }
    @Override public Cursor queryChildDocuments(String id,String[] projection,String sort)throws FileNotFoundException {
        if(!ROOT.equals(id))throw new FileNotFoundException();
        MatrixCursor c=new MatrixCursor(projection==null?DOCS:projection);row(c,SLOW);row(c,FAIL);return c;
    }
    @Override public ParcelFileDescriptor openDocument(String id,String mode,CancellationSignal signal)throws FileNotFoundException {
        if(!"r".equals(mode)||(!SLOW.equals(id)&&!FAIL.equals(id)))throw new FileNotFoundException();
        File fixture=new File(getContext().getFilesDir(),"e4n-provider-fixture.nds");
        if(!fixture.isFile() || fixture.length()<4096 || fixture.length()>1024*1024)throw new FileNotFoundException("Test input absent");
        try {
            ParcelFileDescriptor[] pipe=ParcelFileDescriptor.createReliablePipe();
            new Thread(()->{
                try(FileInputStream in=new FileInputStream(fixture)) {
                    // The write end is closed explicitly so closeWithError can
                    // report the deliberate short/failing stream.
                    ParcelFileDescriptor.AutoCloseOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
                    if(FAIL.equals(id)) {
                        out.write(new byte[2048]);
                        pipe[1].closeWithError("Intentional E4N read failure");
                        return;
                    }
                    byte[] chunk=new byte[4096];
                    for(int n;(n=in.read(chunk))!=-1;) {
                        Thread.sleep(250);
                        out.write(chunk,0,n);
                    }
                    out.close();
                }catch(IOException | InterruptedException e){try{pipe[1].close();}catch(IOException ignored){}}
            },"Plump-test-document").start();
            return pipe[0];
        }catch(IOException e){throw new FileNotFoundException("Test pipe unavailable");}
    }
}
