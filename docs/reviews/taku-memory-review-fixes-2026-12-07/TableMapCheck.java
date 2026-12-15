package org.agentos.memory;
import java.io.*;import java.nio.channels.FileChannel;import java.util.Arrays;
/**
 * Host check of the tokenizer mapping: the table is mapped from the built APK at the entry's data offset, as
 * AssetFileDescriptor gives it on the phone, and must tokenize exactly like the table file it was built from.
 * Arguments: APK, data offset, length, tokenizer.bin.
 */
public final class TableMapCheck{
 public static void main(String[] a)throws Exception{
  Bpe mapped;
  try(FileInputStream in=new FileInputStream(a[0])){mapped=new Bpe(in.getChannel().map(FileChannel.MapMode.READ_ONLY,Long.parseLong(a[1]),Long.parseLong(a[2])));}
  Bpe file=Bpe.open(new File(a[3]));
  String[] texts={"Dinner with Mom at 7pm on Friday","明晚七点和婷婷吃饭","Nguyễn Văn Anh birthday Dec 5","Try Pizzarium on Via della Meloria 🍕"};
  for(String t:texts)if(!Arrays.equals(mapped.encode(t,256),file.encode(t,256)))throw new AssertionError("different tokens for "+t);
  try(FileInputStream in=new FileInputStream(a[0])){new Bpe(in.getChannel().map(FileChannel.MapMode.READ_ONLY,Long.parseLong(a[1])+1,Long.parseLong(a[2])-1));throw new AssertionError("a wrong offset was accepted");}
  catch(IOException rejected){}
  System.out.println("TableMapCheck: the table mapped from the APK tokenizes like the file ("+texts.length+" texts); a wrong offset fails the header check");
 }
}
