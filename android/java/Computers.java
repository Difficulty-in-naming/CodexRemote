package studio.minigames.codexremote;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.*;
import org.json.JSONObject;

final class Computers {
    private static final String ADDRESS="(?:[0-9]{1,3}\\.){3}[0-9]{1,3}:47653:[A-Za-z0-9_-]{43}:[A-Za-z0-9_-]{43}";
    static final String PAIR="CR1:"+ADDRESS+"|CR2:"+ADDRESS+":[a-zA-Z0-9.-]{1,253}:[a-f0-9]{64}";
    private final Context context;
    private final SharedPreferences index;

    Computers(Context context) {
        this.context=context;
        index=context.getSharedPreferences("computers",0);
    }

    SharedPreferences current() {
        return context.getSharedPreferences(index.getString("order","pairing").split(",",2)[0],0);
    }

    // Keep the original preferences file for the pre-upgrade desktop, including its terminal grant.
    private List<String> names() {
        List<String> names=new ArrayList<>();
        String order=index.getString("order","");
        if (!order.isEmpty()) Collections.addAll(names,order.split(","));
        else if (current().contains("code")) names.add("pairing");
        return names;
    }

    private void saveOrder(List<String> names) {
        index.edit().putString("order",names.isEmpty()?null:String.join(",",names)).apply();
    }

    List<SharedPreferences> saved() {
        List<SharedPreferences> result=new ArrayList<>();
        for (String name:names()) {
            SharedPreferences item=context.getSharedPreferences(name,0);
            if (item.contains("code")) result.add(item);
        }
        return result;
    }

    static String label(SharedPreferences item) {
        String[] parts=item.getString("code","").split(":");
        String name=item.getString("name","");
        return name.isEmpty()?parts[1]:name;
    }

    void select(String code) {
        String[] parts=code.split(":");
        String pin=parts[3];
        SharedPreferences legacy=context.getSharedPreferences("pairing",0);
        String name=legacy.getString("code","").contains(":"+pin+":")?"pairing":"pairing-"+pin;
        List<String> saved=names();
        saved.remove(name);
        saved.add(0,name);
        SharedPreferences.Editor edit=context.getSharedPreferences(name,0).edit();
        if (parts.length==7) {
            JSONObject routes=Views.obj("url","wss://"+parts[5],"ticket",parts[6],"relayFirst",true);
            edit.putString("routes:"+pin,routes.toString());
            code="CR1:"+parts[1]+":47653:"+pin+":"+parts[4];
        }
        edit.putString("code",code).apply();
        saveOrder(saved);
    }

    void removeCurrent() {
        List<String> saved=names();
        saved.remove(0);
        current().edit().clear().apply();
        saveOrder(saved);
    }
}
