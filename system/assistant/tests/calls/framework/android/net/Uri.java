package android.net;
public final class Uri {
    private final String value;
    private Uri(String value){this.value=value;}
    public static Uri fromParts(String scheme,String part,String fragment){if(!scheme.equals("tel")||fragment!=null)throw new AssertionError();return new Uri(scheme+":"+part);}
    public static Uri parse(String value){return new Uri(value);}
    @Override public String toString(){return value;}
}
