package android.content;
public final class ClipData {
    private final ClipDescription description;private final java.util.List<Item> items=new java.util.ArrayList<>();
    public ClipData(String label,String text){description=new ClipDescription(label);items.add(new Item(text));}
    public static ClipData newPlainText(CharSequence label,CharSequence text){return new ClipData(label.toString(),text.toString());}
    public ClipDescription getDescription(){return description;}
    public int getItemCount(){return items.size();}
    public Item getItemAt(int i){return items.get(i);}
    public void addItem(Item item){items.add(item);}
    public static final class Item {
        private final String text;public String html;
        public Item(String text){this.text=text;}
        public CharSequence getText(){return text;}
        public String getHtmlText(){return html;}
    }
}
