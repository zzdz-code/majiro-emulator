package org.majiro.player;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.Os;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Save objects in savedata/majiro-android, with recoverable index publication over SAF. */
final class GameSaveDirectory {
    private static final int LIMIT = 32 * 1024 * 1024;
    private static final int INDEX_LIMIT = 60000;
    private static final int INDEX_HEADER = 8 + 32;
    private static final String READY = "storage-ready";
    private final File folder;
    private final ContentResolver resolver;
    private final Uri directory;
    private final Map<String, Uri> files;

    static GameSaveDirectory open(File game, String mode) throws Exception {
        File folder=game.getCanonicalFile();
        for(String component:new String[]{"savedata","majiro-android",mode}){
            File child=new File(folder,component);
            if(!child.getCanonicalFile().getParentFile().equals(folder))
                throw new IOException("存档目录超出游戏文件夹");
            if(!child.isDirectory()&&!child.mkdir())throw new IOException("无法创建 savedata 存档目录");
            folder=child.getCanonicalFile();
        }
        return new GameSaveDirectory(folder,null,null,null);
    }

    static GameSaveDirectory open(ContentResolver resolver,Uri tree,String id,String mode) throws Exception {
        Uri directory=DocumentsContract.buildDocumentUriUsingTree(tree,id);
        for(String name:new String[]{"savedata","majiro-android",mode}){
            Uri child=children(resolver,tree,directory,true).get(name);
            if(child==null)child=DocumentsContract.createDocument(resolver,directory,Document.MIME_TYPE_DIR,name);
            if(child==null)throw new IOException("无法创建 savedata 存档目录");
            verifyName(resolver,child,name);
            directory=child;
        }
        return new GameSaveDirectory(null,resolver,directory,children(resolver,tree,directory,false));
    }

    private GameSaveDirectory(File folder,ContentResolver resolver,Uri directory,Map<String,Uri> files){
        this.folder=folder;this.resolver=resolver;this.directory=directory;this.files=files;
    }

    private static Map<String,Uri> children(ContentResolver resolver,Uri tree,Uri parent,boolean directories)
            throws IOException {
        String[] columns={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE};
        Map<String,Uri> result=new HashMap<>();
        try(Cursor c=resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(
                tree,DocumentsContract.getDocumentId(parent)),columns,null,null,null)){
            if(c==null)throw new IOException("无法读取 savedata 存档目录");
            while(c.moveToNext()){
                if(Document.MIME_TYPE_DIR.equals(c.getString(2))!=directories)continue;
                String name=c.getString(1);
                Uri child=DocumentsContract.buildDocumentUriUsingTree(tree,c.getString(0));
                if(result.put(name,child)!=null)throw new IOException("存档目录存在重名项目");
            }
        }
        return result;
    }

    private static void verifyName(ContentResolver resolver,Uri uri,String name) throws IOException {
        try(Cursor c=resolver.query(uri,new String[]{Document.COLUMN_DISPLAY_NAME},null,null,null)){
            if(c==null||!c.moveToFirst()||!name.equals(c.getString(0)))
                throw new IOException("存档服务未保留文件名："+name);
        }
    }

    private static boolean index(String name){return name.matches("index(?:_[0-9a-f]{64})?\\.mjs");}
    private static boolean object(String name){return name.matches("(?:[0-9a-f]{64}\\.mjb|thumb_[0-9a-f]{64}\\.png)");}

    synchronized void migrate(File previous) throws Exception {
        if(Arrays.equals(readPhysical(READY,LIMIT),new byte[]{1}))return;
        File[] old=previous.listFiles(file->file.isFile()&&(object(file.getName())||index(file.getName())));
        if(old!=null){
            // Publish old indexes only after the objects they refer to are available.
            Arrays.sort(old,(left,right)->Boolean.compare(index(left.getName()),index(right.getName())));
            for(File file:old){
                String name=file.getName();
                if(index(name)&&exists(name))continue;
                byte[] oldBytes;
                try(InputStream stream=new FileInputStream(file)){oldBytes=readBounded(stream,LIMIT);}
                byte[] existing=read(name);
                if(!Arrays.equals(existing,oldBytes))write(name,oldBytes);
            }
        }
        writePhysical(READY,new byte[]{1});
        if(!Arrays.equals(readPhysical(READY,LIMIT),new byte[]{1}))
            throw new IOException("无法验证 savedata 存档目录");
    }

    synchronized boolean exists(String name) throws Exception {
        if(folder==null&&index(name))return activeIndex(name)!=null;
        return folder!=null?localFile(name).isFile():files.containsKey(name);
    }

    synchronized byte[] read(String name) throws Exception {
        if(folder!=null||!index(name))return readPhysical(name,LIMIT);
        Record record=activeIndex(name);
        return record==null?null:record.body;
    }

    synchronized void write(String name,byte[] data) throws Exception {
        if(data.length>LIMIT)throw new IOException("存档文件超出大小限制");
        if(folder!=null||!index(name)){
            writePhysical(name,data);
            if(folder==null&&!Arrays.equals(readPhysical(name,LIMIT),data))
                throw new IOException("无法验证写入的存档文件："+name);
            return;
        }
        if(data.length>INDEX_LIMIT)throw new IOException("存档索引超出大小限制");
        Record active=activeIndex(name);
        int next=active==null?0:1-active.slot;
        long sequence=active==null?1:Math.addExact(active.sequence,1);
        byte[] sequenceBytes=ByteBuffer.allocate(8).putLong(sequence).array();
        byte[] record=ByteBuffer.allocate(INDEX_HEADER+data.length)
            .put(sequenceBytes).put(digest(sequenceBytes,data)).put(data).array();
        String target=name+"."+next;
        writePhysical(target,record);
        if(!Arrays.equals(readPhysical(target,INDEX_LIMIT+INDEX_HEADER),record))
            throw new IOException("无法验证写入的存档索引");
    }

    synchronized void delete(String name) throws Exception {
        if(index(name))throw new IOException("不能删除存档索引");
        if(folder!=null){
            File file=localFile(name);
            if(file.exists()&&!file.delete())throw new IOException("无法删除存档文件");
            return;
        }
        Uri uri=files.get(name);
        if(uri!=null&&!DocumentsContract.deleteDocument(resolver,uri))throw new IOException("无法删除存档文件");
        files.remove(name);
    }

    private static final class Record {
        final long sequence;
        final int slot;
        final byte[] body;
        Record(long sequence,int slot,byte[] body){this.sequence=sequence;this.slot=slot;this.body=body;}
    }
    private Record activeIndex(String name) throws Exception {
        Record current=null;
        boolean present=false;
        for(int slot=0;slot<2;slot++){
            String key=name+"."+slot;
            present|=files.containsKey(key);
            byte[] data=readPhysical(key,LIMIT);
            if(data==null||data.length<INDEX_HEADER||data.length>INDEX_LIMIT+INDEX_HEADER)continue;
            byte[] sequence=Arrays.copyOfRange(data,0,8),body=Arrays.copyOfRange(data,INDEX_HEADER,data.length);
            long value=ByteBuffer.wrap(sequence).getLong();
            if(value<=0||!Arrays.equals(Arrays.copyOfRange(data,8,INDEX_HEADER),digest(sequence,body)))continue;
            if(current==null||current.sequence<value)current=new Record(value,slot,body);
        }
        if(current==null&&present&&Arrays.equals(readPhysical(READY,LIMIT),new byte[]{1}))
            throw new IOException("存档索引损坏："+name);
        return current;
    }
    private static byte[] digest(byte[] sequence,byte[] body) throws Exception {
        MessageDigest hash=MessageDigest.getInstance("SHA-256");
        hash.update(sequence);
        return hash.digest(body);
    }
    private File localFile(String name) throws IOException {
        File file=new File(folder,name);
        if(!file.getCanonicalFile().getParentFile().equals(folder))throw new IOException("存档文件超出游戏目录");
        return file;
    }
    private byte[] readPhysical(String name,int limit) throws Exception {
        if(folder!=null){
            File file=localFile(name);
            if(!file.isFile())return null;
            try(InputStream stream=new FileInputStream(file)){return readBounded(stream,limit);}
        }
        Uri uri=files.get(name);
        if(uri==null)return null;
        try(InputStream stream=resolver.openInputStream(uri)){
            if(stream==null)throw new IOException("无法读取存档文件："+name);
            return readBounded(stream,limit);
        }
    }
    private static byte[] readBounded(InputStream stream,int limit) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        byte[] buffer=new byte[8192];int count;
        while((count=stream.read(buffer))!=-1){
            if(bytes.size()>limit-count)throw new IOException("存档文件超出大小限制");
            bytes.write(buffer,0,count);
        }
        return bytes.toByteArray();
    }
    private void writePhysical(String name,byte[] data) throws Exception {
        if(folder!=null){
            File pending=localFile(name+".writing");
            try(FileOutputStream stream=new FileOutputStream(pending)){
                stream.write(data);stream.getFD().sync();
            }
            Os.rename(pending.getAbsolutePath(),localFile(name).getAbsolutePath());
            return;
        }
        Uri uri=files.get(name);
        if(uri==null){
            uri=DocumentsContract.createDocument(resolver,directory,"application/octet-stream",name);
            if(uri==null)throw new IOException("无法创建存档文件："+name);
            verifyName(resolver,uri,name);
            files.put(name,uri);
        }
        try(OutputStream stream=resolver.openOutputStream(uri,"wt")){
            if(stream==null)throw new IOException("无法写入存档文件："+name);
            stream.write(data);stream.flush();
        }
    }
}
