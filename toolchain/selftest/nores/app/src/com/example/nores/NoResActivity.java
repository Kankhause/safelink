package com.example.nores;
import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
public class NoResActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(new TextView(this));
    }
}
