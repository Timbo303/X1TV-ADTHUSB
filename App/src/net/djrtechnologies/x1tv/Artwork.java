// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only the focused listing may cause a download. Scrolling skips intermediate listings. */
final class Artwork {
    private View owner;
    private final File folder;
    private final ExecutorService thread=Executors.newSingleThreadExecutor();
    private final LruCache<String,Bitmap> images=new LruCache<String,Bitmap>(24<<20) {   // bytes
        @Override protected int sizeOf(String key,Bitmap b) { return b.getAllocationByteCount(); }
    };
    private volatile String requested="";
    private volatile boolean loading;
    Bitmap poster;
    boolean online;
    /** The requested listing's art couldn't be had (no internet, a bad link). */
    boolean failed;
    /** Whether the requested listing will show art: so its row can open before the image arrives. */
    boolean expected() {
        return !requested.isEmpty() && (poster!=null || (!failed && (!online || Internet.INSTANCE.enabled)));
    }
    Artwork(View owner) {
        this.owner=owner;
        folder=new File(owner.getContext().getCacheDir(),"posters");
    }
    void request(String ref) {
        if(ref.equals(requested)) return;
        requested=ref;
        online=ref.startsWith("http://")||ref.startsWith("https://");
        poster=shown(ref)?images.get(ref):null;
        failed=false;
        owner.removeCallbacks(load);
        if(!ref.isEmpty() && poster==null && shown(ref)) owner.postDelayed(load,120);
    }
    /** Internet art stays cached (memory and disk) but is hidden while Internet services are off. */
    private boolean shown(String ref) {
        return Internet.INSTANCE.enabled || !(ref.startsWith("http://")||ref.startsWith("https://"));
    }
    /** Internet services changed: ask again, so cached internet art hides or comes back. */
    void refresh() {
        String ref=requested;
        requested="";
        request(ref);
        owner.invalidate();
    }
    private final Runnable load=()->{
        if(loading) return;
        String ref=requested;
        boolean remote=online;
        loading=true;
        thread.execute(()->{
            Bitmap b=null;
            try {
                if(remote) { if(Internet.INSTANCE.enabled) b=fetch(ref); }
                else if(ref.matches("[A-Za-z0-9_.-]+") && !ref.startsWith(".")) {
                    File local=new File(owner.getContext().getFilesDir(),"guide/img/"+ref);
                    if(local.isFile()&&local.length()<=2097152) b=decode(Files.readAllBytes(local.toPath()));
                }
            } catch(Exception ignored) { /* Leave the broadcast logo visible. */ }
            if(b!=null) images.put(ref,b);
            owner.post(()->finish(ref));
        });
    };
    private void finish(String ref) {
        loading=false;
        if(requested.equals(ref)) { poster=shown(ref)?images.get(ref):null; failed=poster==null; owner.invalidate(); }
        else if(!requested.isEmpty() && poster==null) { owner.removeCallbacks(load); owner.postDelayed(load,150); }
    }
    private Bitmap fetch(String ref) throws Exception {
        folder.mkdirs();
        byte[] key=MessageDigest.getInstance("SHA-256").digest(ref.getBytes(StandardCharsets.UTF_8));
        File f=new File(folder,android.util.Base64.encodeToString(key,android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING));
        if(f.isFile() && f.length()<=2097152 && System.currentTimeMillis()-f.lastModified()<7*86400000L) {
            Bitmap cached=decode(Files.readAllBytes(f.toPath()));
            if(cached!=null) return cached;
        }
        if(!Internet.INSTANCE.enabled || !requested.equals(ref)) return null;
        byte[] bytes=Internet.INSTANCE.get("Artwork",ref,true,2097152);
        Bitmap bitmap=decode(bytes);
        if(bitmap==null) return null;
        File[] entries=folder.listFiles();
        if(entries!=null && entries.length>=96) {
            Arrays.sort(entries,Comparator.comparingLong(File::lastModified));
            for(int i=0;i<=entries.length-96;i++) entries[i].delete();
        }
        try(FileOutputStream out=new FileOutputStream(f)) { out.write(bytes); }
        return bitmap;
    }
    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options options=new BitmapFactory.Options();
        options.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(data,0,data.length,options);
        if(options.outWidth<1||options.outHeight<1||options.outWidth>8192||options.outHeight>8192) return null;
        options.inJustDecodeBounds=false;
        options.inSampleSize=1;
        while(Math.max(options.outWidth,options.outHeight)/options.inSampleSize>640) options.inSampleSize*=2;
        return BitmapFactory.decodeByteArray(data,0,data.length,options);
    }
    void close() { requested=""; owner.removeCallbacks(load); poster=null; failed=false; }
    void shutdown() { close(); thread.shutdownNow(); }
}
