import java.util.*;
import com.lealone.db.index.standard.StandardDataType;
import com.lealone.db.result.SortOrder;
import com.lealone.db.value.*;
import com.lealone.storage.StorageMapCursor;
import com.lealone.storage.StorageSetting;
import com.lealone.storage.aose.AOStorage;
import com.lealone.storage.aose.AOStorageBuilder;
import com.lealone.storage.aose.btree.BTreeMap;

public class JavaValueMapOpen {
  static String desc(Value v) {
    switch (v.getType()) {
      case Value.STRING: return "s:" + v.getString();
      case Value.ARRAY: {
        ValueArray a = (ValueArray) v;
        return "a:" + a.getList().length + ":" + desc(a.getList()[0]) + ":" + desc(a.getList()[2]);
      }
      case Value.BYTES: {
        ValueBytes b = (ValueBytes) v;
        return "b:" + b.getBytesNoCopy().length;
      }
      case Value.ENUM: return "e:" + v.getInt();
      case Value.INT: return "i:" + v.getInt();
      case Value.LONG: return "l:" + v.getLong();
      default: return "o:" + v.getType();
    }
  }

  public static void main(String[] args) throws Exception {
    String storagePath = args[0];
    String mapName = args[1];
    String mode = args[2];
    Map<String, String> cfg = new HashMap<>();
    cfg.put(StorageSetting.STORAGE_PATH.name(), storagePath);
    AOStorage storage = new AOStorageBuilder(cfg).openStorage();
    StandardDataType type = new StandardDataType(CompareMode.getInstance(null, 0, false),
        new int[] { SortOrder.ASCENDING, SortOrder.ASCENDING });
    BTreeMap<Value, Value> map = storage.openBTreeMap(mapName, type, type, new HashMap<>());
    if (mode.equals("read")) {
      StorageMapCursor<Value, Value> cur = map.cursor();
      while (cur.next()) {
        Value k = cur.getKey();
        Value v = cur.getValue();
        System.out.println("K" + k.getLong() + "=" + desc(v));
      }
    } else {
      map.put(ValueLong.get(1), ValueString.get("one"));
      Value[] arr = new Value[] { ValueInt.get(7), ValueString.get("x"), ValueEnum.get(2) };
      map.put(ValueLong.get(2), ValueArray.get(arr));
      map.put(ValueLong.get(3), ValueBytes.get(new byte[] { 1, 2, 3 }));
      map.save();
      System.out.println("WROTE=" + map.size());
    }
    map.close();
    storage.close();
  }
}
