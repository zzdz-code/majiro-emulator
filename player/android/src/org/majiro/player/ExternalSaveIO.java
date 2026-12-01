package org.majiro.player;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

/** One SAF request at a time. The owner VM blocks; UI callbacks never touch VM. */
public final class ExternalSaveIO {
    static final String WINDOWS_IMPORT_EXTRA="windows_import_document";
    private static final int REQUEST_FAMILY=0x8000;
    private static final int LIMIT=32*1024*1024;
    private static Request pending;
    private static int requestSequence;
    private static final class Request {
        final String action,data;
        int requestCode;
        final CountDownLatch completed=new CountDownLatch(1);
        volatile String result="CANCEL";
        volatile Exception failure;
        boolean claimed;
        volatile boolean cancelled;
        boolean publishing;
        Request(String action,String data){this.action=action;this.data=data;}
    }
    private ExternalSaveIO(){}
    public static String exchange(final Activity activity,String action,String data) throws Exception {
        if(!action.equals("save")&&!action.equals("load"))
            throw new IllegalArgumentException("external save action");
        if(data==null||data.length()>LIMIT)throw new IllegalArgumentException("external save size bound");
        final Request request=new Request(action,data);
        synchronized(ExternalSaveIO.class){
            if(pending!=null)throw new IllegalStateException("external save picker already active");
            requestSequence=(requestSequence+1)&0x1fff;
            request.requestCode=REQUEST_FAMILY|requestSequence;
            pending=request;
        }
        activity.runOnUiThread(new Runnable(){@Override public void run(){
            synchronized(ExternalSaveIO.class){if(pending!=request)return;}
            try{
                Intent intent=new Intent(request.action.equals("save")?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/octet-stream");
                if(request.action.equals("save"))intent.putExtra(Intent.EXTRA_TITLE,"majiro-checkpoint.mjsav");
                activity.startActivityForResult(intent,request.requestCode);
            }catch(Exception failure){finish(request,"CANCEL",failure);}
        }});
        try{request.completed.await();}
        catch(InterruptedException interrupted){cancel(request);throw interrupted;}
        if(request.failure!=null)throw request.failure;
        return request.result;
    }
    private static void finish(Request request,String result,Exception failure){
        synchronized(ExternalSaveIO.class){
            if(pending!=request)return;
            pending=null;request.result=result;request.failure=failure;request.completed.countDown();
        }
    }
    public static boolean result(final Activity activity,int code,int result,Intent data){
        if((code&0xe000)!=REQUEST_FAMILY)return false;
        final Request request;
        synchronized(ExternalSaveIO.class){
            request=pending;
            if(request==null||code!=request.requestCode||request.claimed)return true;
            request.claimed=true;
        }
        if(result!=Activity.RESULT_OK||data==null||data.getData()==null){
            finish(request,"CANCEL",null);return true;
        }
        final Uri uri=data.getData();
        new Thread(new Runnable(){@Override public void run(){
            try{
                synchronized(ExternalSaveIO.class){
                    if(pending!=request)return;
                    if(request.cancelled){finish(request,"CANCEL",null);return;}
                }
                if(request.action.equals("save")){
                    byte[] bytes=request.data.getBytes(StandardCharsets.UTF_8);
                    if(bytes.length>LIMIT)throw new IllegalArgumentException("external save encoded size bound");
                    synchronized(ExternalSaveIO.class){
                        if(request.cancelled){finish(request,"CANCEL",null);return;}
                        // Opening in "wt" can already truncate the destination.
                        // Once opening begins, finish the publication and report
                        // its result even if cancellation arrives in the provider.
                        request.publishing=true;
                    }
                    try(OutputStream stream=activity.getContentResolver().openOutputStream(uri,"wt")){
                        if(stream==null)throw new IllegalStateException("external save destination unavailable");
                        stream.write(bytes);stream.flush();
                    }
                    finish(request,"OK",null);
                }else{
                    finish(request,read(activity,uri,LIMIT,()->request.cancelled),null);
                }
            }catch(Exception failure){finish(request,"CANCEL",failure);}
        }},"majiro-external-save").start();
        return true;
    }
    static byte[][] readWindowsImport(Activity activity) throws Exception {
        Intent intent=activity.getIntent();
        if(!intent.getBooleanExtra(WINDOWS_IMPORT_EXTRA,false))return null;
        ClipData files=intent.getClipData();
        intent.removeExtra(WINDOWS_IMPORT_EXTRA);
        intent.setClipData(null);
        if(files==null||files.getItemCount()<1||files.getItemCount()>3)
            throw new IllegalArgumentException("请选择要导入的 Windows 存档");
        // Order is shared with windows_import_files in the native host.
        byte[][] saves=new byte[4][];
        for(int index=0;index<files.getItemCount();index++){
            Uri uri=files.getItemAt(index).getUri();
            if(uri==null||!"content".equals(uri.getScheme()))
                throw new IllegalArgumentException("无法访问所选存档文件");
            String name=displayName(activity,uri);
            int kind;
            if(name.endsWith(".sav"))kind=0;
            else if(name.equals("majiro_readmark.mss"))kind=2;
            else if(name.endsWith(".mss"))kind=1;
            else if(name.endsWith(".mjimport")&&files.getItemCount()==1)kind=3;
            else throw new IllegalArgumentException("请选择 .sav 或 .mss 存档文件");
            if(saves[kind]!=null)
                throw new IllegalArgumentException("每种存档请只选择一个文件");
            byte[] data=readBytes(activity,uri,(kind==3?4:1)*1024*1024,activity::isFinishing);
            if(data==null)return null;
            if(data.length==0)throw new IllegalArgumentException("所选存档是空文件");
            saves[kind]=data;
        }
        return saves;
    }
    private static String displayName(Activity activity,Uri uri) {
        try(Cursor cursor=activity.getContentResolver().query(
                uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(cursor!=null&&cursor.moveToFirst()&&!cursor.isNull(0))
                return cursor.getString(0).toLowerCase(Locale.ROOT);
        }
        throw new IllegalArgumentException("无法读取存档文件名");
    }
    private static String read(Activity activity,Uri uri,int limit,BooleanSupplier cancelled) throws Exception {
        byte[] raw=readBytes(activity,uri,limit,cancelled);
        if(raw==null)return "CANCEL";
        for(byte value:raw)if(value<0)throw new IllegalArgumentException("external portable save must be ASCII");
        return "OK\n"+new String(raw,StandardCharsets.US_ASCII);
    }
    private static byte[] readBytes(Activity activity,Uri uri,int limit,BooleanSupplier cancelled) throws Exception {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(InputStream stream=activity.getContentResolver().openInputStream(uri)){
            if(stream==null)throw new IllegalStateException("external save source unavailable");
            byte[] buffer=new byte[65536];int count;
            while(!cancelled.getAsBoolean()&&(count=stream.read(buffer))!=-1){
                if(bytes.size()>limit-count)throw new IllegalArgumentException("external save size bound");
                bytes.write(buffer,0,count);
            }
        }
        return cancelled.getAsBoolean()?null:bytes.toByteArray();
    }
    public static void cancel(){
        Request request;
        synchronized(ExternalSaveIO.class){request=pending;}
        if(request!=null)cancel(request);
    }
    private static synchronized void cancel(Request request){
        if(pending!=request||request.publishing)return;
        request.cancelled=true;
        // A claimed worker can still be inside an external provider. It
        // retains the slot until it closes its stream, preventing a new
        // exchange from racing a cancelled writer.
        if(!request.claimed)finish(request,"CANCEL",null);
    }
}
