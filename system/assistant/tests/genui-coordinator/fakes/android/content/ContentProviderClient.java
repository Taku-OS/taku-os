package android.content;

import android.os.Bundle;

public class ContentProviderClient implements AutoCloseable {
    private final ContentResolver resolver;
    private final String authority;

    ContentProviderClient(ContentResolver resolver, String authority) {
        this.resolver = resolver;
        this.authority = authority;
    }

    public Bundle call(String method, String argument, Bundle extras) {
        return new Bundle(resolver.answer(authority, method, argument, extras));
    }

    @Override public void close() {}
}
