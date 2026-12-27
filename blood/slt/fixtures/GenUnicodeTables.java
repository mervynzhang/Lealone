// Generates slt/unicode_tables.blood from the running JDK's Unicode data.
// Usage (JDK 21):
//   javac -d /tmp slt/fixtures/GenUnicodeTables.java
//   java --add-opens java.base/java.lang=ALL-UNNAMED \
//        --add-opens java.base/java.util.regex=ALL-UNNAMED \
//        -cp /tmp GenUnicodeTables > slt/unicode_tables.blood

import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.IntPredicate;

public class GenUnicodeTables {
    static String norm(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_' || c == '-' || c == ' ') continue;
            if (c >= 'a' && c <= 'z') c = (char) (c - 32);
            sb.append(c);
        }
        return sb.toString();
    }

    static List<int[]> ranges(IntPredicate p) {
        List<int[]> out = new ArrayList<>();
        int start = -1;
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            boolean in = p.test(cp);
            if (in && start < 0) start = cp;
            if (!in && start >= 0) { out.add(new int[]{start, cp - 1}); start = -1; }
        }
        if (start >= 0) out.add(new int[]{start, 0x10FFFF});
        return out;
    }

    static String contentKey(List<int[]> rs) {
        StringBuilder sb = new StringBuilder();
        for (int[] r : rs) sb.append(r[0]).append(',').append(r[1]).append(';');
        return sb.toString();
    }

    static void emitArray(StringBuilder sb, String name, List<Integer> vals) {
        sb.append("const ").append(name).append(": [u32; ").append(vals.size()).append("] = [");
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) sb.append(i % 16 == 0 ? ",\n    " : ", ");
            int v = vals.get(i);
            sb.append(v).append("u32");
        }
        sb.append("]\n\n");
    }

    static void emitIfChain(StringBuilder sb, String fn, String retType, String retExprPrefix,
                            String suffix, LinkedHashMap<String, Integer> nameToIdx) {
        sb.append("pub fn ").append(fn).append("(nm: str, c: u32) -> ").append(retType).append(" {\n");
        if (retExprPrefix.equals("Option<bool>")) {
            // handled by callers
        }
        for (Map.Entry<String, Integer> e : nameToIdx.entrySet()) {
            sb.append("    if nm == \"").append(e.getKey()).append("\" { return ")
              .append(retExprPrefix).append(e.getValue()).append(suffix).append(" }\n");
        }
        if (retType.equals("bool")) sb.append("    false\n}\n\n");
        else if (retType.equals("Option<bool>")) sb.append("    Option.None\n}\n\n");
        else sb.append("    u64.MAX\n}\n\n");
    }

    static void emitNameIndex(StringBuilder sb, String prefix, LinkedHashMap<String, Integer> names) {
        List<String> sorted = new ArrayList<>(names.keySet());
        Collections.sort(sorted);
        sb.append("pub fn rx_unicode_").append(prefix).append("_alias_count() -> u64 { ")
          .append(sorted.size()).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_").append(prefix).append("_alias_name(i: u64) -> str {\n");
        for (int i = 0; i < sorted.size(); i++) {
            sb.append("    if i == ").append(i).append("u64 { return \"").append(sorted.get(i)).append("\" }\n");
        }
        sb.append("    \"\"\n}\n\n");
    }

    static void emitNameIdIndex(StringBuilder sb, String prefix, LinkedHashMap<String, Integer> names) {
        List<String> sorted = new ArrayList<>(names.keySet());
        Collections.sort(sorted);
        sb.append("pub fn rx_unicode_").append(prefix).append("_alias_count() -> u64 { ")
          .append(sorted.size()).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_").append(prefix).append("_alias_name(i: u64) -> str {\n");
        for (int i = 0; i < sorted.size(); i++) {
            sb.append("    if i == ").append(i).append("u64 { return \"").append(sorted.get(i)).append("\" }\n");
        }
        sb.append("    \"\"\n}\n\n");
        sb.append("pub fn rx_unicode_").append(prefix).append("_alias_id(i: u64) -> u64 {\n");
        for (int i = 0; i < sorted.size(); i++) {
            sb.append("    if i == ").append(i).append("u64 { return ").append(names.get(sorted.get(i))).append("u64 }\n");
        }
        sb.append("    u64.MAX\n}\n\n");
    }

    static String sliceSplit(String name, int offset, int count) {
        return name + "[" + offset + "u64]";
    }

    public static void main(String[] args) throws Exception {
        Class<?> cpClass = Class.forName("java.util.regex.CharPredicates");
        Class<?> cpIface = Class.forName("java.util.regex.Pattern$CharPredicate");
        Method isM = cpIface.getMethod("is", int.class);
        isM.setAccessible(true);

        // Category code mapping (our stable 0..29 order).
        int[] javaTypes = {
            Character.UNASSIGNED, Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER,
            Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK,
            Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
            Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE,
            Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
            Character.CONNECTOR_PUNCTUATION, Character.OTHER_PUNCTUATION,
            Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL,
            Character.OTHER_SYMBOL
        };
        HashMap<Integer, Integer> typeToCode = new HashMap<>();
        for (int i = 0; i < javaTypes.length; i++) typeToCode.put(javaTypes[i], i);

        // Category aliases -> bit mask of category codes.
        LinkedHashMap<String, Long> catAliases = new LinkedHashMap<>();
        String[] shortCats = {"CN","LU","LL","LT","LM","LO","MN","MC","ME","ND","NL","NO",
            "ZS","ZL","ZP","CC","CF","CO","CS","PD","PS","PE","PC","PO","PI","PF","SM","SC","SK","SO"};
        for (int i = 0; i < shortCats.length; i++) catAliases.put(shortCats[i], 1L << i);
        // Group masks.
        long lMask = 0, lcMask = 0, mMask = 0, nMask = 0, pMask = 0, zMask = 0, sMask = 0, cMask = 0;
        for (int i = 1; i <= 5; i++) lMask |= 1L << i;
        for (int i = 1; i <= 3; i++) lcMask |= 1L << i;
        for (int i = 6; i <= 8; i++) mMask |= 1L << i;
        for (int i = 9; i <= 11; i++) nMask |= 1L << i;
        for (int i = 12; i <= 14; i++) zMask |= 1L << i;
        for (int i = 15; i <= 18; i++) cMask |= 1L << i;
        cMask |= 1L << 0;
        for (int i = 19; i <= 25; i++) pMask |= 1L << i;
        for (int i = 26; i <= 29; i++) sMask |= 1L << i;
        catAliases.put("L", lMask);
        catAliases.put("LC", lcMask);
        catAliases.put("M", mMask);
        catAliases.put("N", nMask);
        catAliases.put("P", pMask);
        catAliases.put("Z", zMask);
        catAliases.put("S", sMask);
        catAliases.put("C", cMask);
        String[][] catLong = {
            {"UNASSIGNED","CN"}, {"UPPERCASELETTER","LU"}, {"LOWERCASELETTER","LL"},
            {"TITLECASELETTER","LT"}, {"MODIFIERLETTER","LM"}, {"OTHERLETTER","LO"},
            {"NONSPACINGMARK","MN"}, {"SPACINGMARK","MC"}, {"COMBININGSPACINGMARK","MC"},
            {"ENCLOSINGMARK","ME"}, {"DECIMALNUMBER","ND"}, {"LETTERNUMBER","NL"},
            {"OTHERNUMBER","NO"}, {"SPACESEPARATOR","ZS"}, {"LINESEPARATOR","ZL"},
            {"PARAGRAPHSEPARATOR","ZP"}, {"CONTROL","CC"}, {"FORMAT","CF"},
            {"PRIVATEUSE","CO"}, {"SURROGATE","CS"}, {"DASHPUNCTUATION","PD"},
            {"OPENPUNCTUATION","PS"}, {"CLOSEPUNCTUATION","PE"},
            {"CONNECTORPUNCTUATION","PC"}, {"OTHERPUNCTUATION","PO"},
            {"INITIALPUNCTUATION","PI"}, {"FINALPUNCTUATION","PF"},
            {"MATHSYMBOL","SM"}, {"CURRENCYSYMBOL","SC"}, {"MODIFIERSYMBOL","SK"},
            {"OTHERSYMBOL","SO"}, {"OTHER","C"}, {"LETTER","L"}, {"CASEDLETTER","LC"},
            {"MARK","M"}, {"NUMBER","N"}, {"PUNCTUATION","P"}, {"SEPARATOR","Z"}, {"SYMBOL","S"}
        };
        for (String[] a : catLong) catAliases.put(a[0], catAliases.get(a[1]));

        // Category partition ranges.
        List<Integer> catData = new ArrayList<>();
        int catLast = -1, catStart = 0;
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            int code = typeToCode.get(Character.getType(cp));
            if (cp == 0) { catLast = code; catStart = 0; }
            else if (code != catLast) {
                catData.add(catStart); catData.add(cp - 1); catData.add(catLast);
                catLast = code; catStart = cp;
            }
        }
        catData.add(catStart); catData.add(0x10FFFF); catData.add(catLast);

        // Script partition ranges.
        List<Integer> scriptData = new ArrayList<>();
        Character.UnicodeScript scriptLast = null;
        int scriptStart = 0;
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            Character.UnicodeScript s = Character.UnicodeScript.of(cp);
            if (cp == 0) { scriptLast = s; scriptStart = 0; }
            else if (s != scriptLast) {
                scriptData.add(scriptStart); scriptData.add(cp - 1); scriptData.add(scriptLast.ordinal());
                scriptLast = s; scriptStart = cp;
            }
        }
        scriptData.add(scriptStart); scriptData.add(0x10FFFF); scriptData.add(scriptLast.ordinal());

        // Script alias map.
        Field scriptAliasField = Character.UnicodeScript.class.getDeclaredField("aliases");
        scriptAliasField.setAccessible(true);
        Map<?, ?> scriptAliasMap = (Map<?, ?>) scriptAliasField.get(null);
        LinkedHashMap<String, Integer> scriptNames = new LinkedHashMap<>();
        for (Character.UnicodeScript s : Character.UnicodeScript.values()) {
            scriptNames.put(norm(s.name()), s.ordinal());
        }
        for (Map.Entry<?, ?> e : scriptAliasMap.entrySet()) {
            Character.UnicodeScript s = (Character.UnicodeScript) e.getValue();
            scriptNames.put(norm(e.getKey().toString()), s.ordinal());
        }
        // Backward-compatible aliases kept from the previous Blood table.
        scriptNames.put("HANS", Character.UnicodeScript.HAN.ordinal());
        scriptNames.put("HANT", Character.UnicodeScript.HAN.ordinal());
        TreeMap<String, Integer> scriptNamesSorted = new TreeMap<>(scriptNames);

        // Block ranges: collect min/max for each UnicodeBlock, sorted by start.
        TreeMap<Integer, Character.UnicodeBlock> blockByStart = new TreeMap<>();
        HashMap<Character.UnicodeBlock, Integer> blockStart = new HashMap<>();
        HashMap<Character.UnicodeBlock, Integer> blockEnd = new HashMap<>();
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            Character.UnicodeBlock b = Character.UnicodeBlock.of(cp);
            if (b == null) continue;
            blockStart.putIfAbsent(b, cp);
            blockEnd.put(b, cp);
        }
        List<Character.UnicodeBlock> blocks = new ArrayList<>(blockStart.keySet());
        blocks.sort(Comparator.comparingInt(b -> blockStart.get(b)));
        HashMap<Character.UnicodeBlock, Integer> blockId = new HashMap<>();
        List<Integer> blockData = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            Character.UnicodeBlock b = blocks.get(i);
            blockId.put(b, i);
            blockData.add(blockStart.get(b)); blockData.add(blockEnd.get(b)); blockData.add(i);
        }
        Field blockMapField = Character.UnicodeBlock.class.getDeclaredField("map");
        blockMapField.setAccessible(true);
        Map<?, ?> blockMap = (Map<?, ?>) blockMapField.get(null);
        LinkedHashMap<String, Integer> blockNames = new LinkedHashMap<>();
        for (Character.UnicodeBlock b : blocks) {
            blockNames.put(norm(b.toString()), blockId.get(b));
        }
        for (Map.Entry<?, ?> e : blockMap.entrySet()) {
            Character.UnicodeBlock b = (Character.UnicodeBlock) e.getValue();
            Integer id = blockId.get(b);
            if (id != null) blockNames.put(norm(e.getKey().toString()), id);
        }
        for (Field f : Character.UnicodeBlock.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == Character.UnicodeBlock.class) {
                Character.UnicodeBlock b = (Character.UnicodeBlock) f.get(null);
                Integer id = blockId.get(b);
                if (id != null) blockNames.put(norm(f.getName()), id);
            }
        }
        TreeMap<String, Integer> blockNamesSorted = new TreeMap<>(blockNames);

        // Binary / property predicates (unique tables).
        Method forUni = cpClass.getDeclaredMethod("forUnicodeProperty", String.class, boolean.class);
        forUni.setAccessible(true);
        Method forPosix = cpClass.getDeclaredMethod("forPOSIXName", String.class, boolean.class);
        forPosix.setAccessible(true);
        Method forProp = cpClass.getDeclaredMethod("forProperty", String.class, boolean.class);
        forProp.setAccessible(true);

        LinkedHashMap<String, Object> sourcePreds = new LinkedHashMap<>();
        for (String n : new String[]{"ALPHABETIC","ASSIGNED","CONTROL","EMOJI","EMOJI_PRESENTATION",
                "EMOJI_MODIFIER","EMOJI_MODIFIER_BASE","EMOJI_COMPONENT","EXTENDED_PICTOGRAPHIC",
                "HEX_DIGIT","IDEOGRAPHIC","JOIN_CONTROL","LETTER","LOWERCASE",
                "NONCHARACTER_CODE_POINT","TITLECASE","PUNCTUATION","UPPERCASE","WHITE_SPACE","WORD"}) {
            sourcePreds.put("BIN_" + n, forUni.invoke(null, n, false));
        }
        for (String n : new String[]{"ALNUM","ALPHA","BLANK","CNTRL","DIGIT","GRAPH","LOWER","PRINT",
                "PUNCT","SPACE","UPPER","XDIGIT"}) {
            sourcePreds.put("POSIX_" + n, forPosix.invoke(null, n, false));
        }
        String[][] jprops = {
            {"JAVA_LOWERCASE","javaLowerCase"}, {"JAVA_UPPERCASE","javaUpperCase"},
            {"JAVA_ALPHABETIC","javaAlphabetic"}, {"JAVA_IDEOGRAPHIC","javaIdeographic"},
            {"JAVA_TITLECASE","javaTitleCase"}, {"JAVA_DIGIT","javaDigit"},
            {"JAVA_DEFINED","javaDefined"}, {"JAVA_LETTER","javaLetter"},
            {"JAVA_LETTERORDIGIT","javaLetterOrDigit"}, {"JAVA_JAVAIDENTIFIERSTART","javaJavaIdentifierStart"},
            {"JAVA_JAVAIDENTIFIERPART","javaJavaIdentifierPart"},
            {"JAVA_UNICODEIDENTIFIERSTART","javaUnicodeIdentifierStart"},
            {"JAVA_UNICODEIDENTIFIERPART","javaUnicodeIdentifierPart"},
            {"JAVA_IDENTIFIERIGNORABLE","javaIdentifierIgnorable"},
            {"JAVA_SPACECHAR","javaSpaceChar"}, {"JAVA_WHITESPACE","javaWhitespace"},
            {"JAVA_ISOCONTROL","javaISOControl"}, {"JAVA_MIRRORED","javaMirrored"}
        };
        for (String[] jp : jprops) sourcePreds.put(jp[0], forProp.invoke(null, jp[1], false));
        sourcePreds.put("JAVA_LD", forProp.invoke(null, "LD", false));
        sourcePreds.put("JAVA_L1", forProp.invoke(null, "L1", false));
        sourcePreds.put("JAVA_ALL", forProp.invoke(null, "all", false));

        // Compute ranges and dedupe by content.
        LinkedHashMap<String, List<int[]>> sourceRanges = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : sourcePreds.entrySet()) {
            final Object pred = e.getValue();
            List<int[]> rs = ranges(cp -> {
                try { return (Boolean) isM.invoke(pred, cp); }
                catch (Exception ex) { throw new RuntimeException(ex); }
            });
            sourceRanges.put(e.getKey(), rs);
        }
        // Add ASCII as an extra table.
        List<int[]> asciiRanges = new ArrayList<>();
        asciiRanges.add(new int[]{0, 127});
        sourceRanges.put("BIN_ASCII", asciiRanges);

        LinkedHashMap<String, Integer> tableByContent = new LinkedHashMap<>();
        List<List<int[]>> uniqueTables = new ArrayList<>();
        HashMap<String, Integer> sourceTable = new HashMap<>();
        for (Map.Entry<String, List<int[]>> e : sourceRanges.entrySet()) {
            String key = contentKey(e.getValue());
            Integer id = tableByContent.get(key);
            if (id == null) { id = uniqueTables.size(); tableByContent.put(key, id); uniqueTables.add(e.getValue()); }
            sourceTable.put(e.getKey(), id);
        }
        List<Integer> propData = new ArrayList<>();
        int[] propOffset = new int[uniqueTables.size()];
        int[] propCount = new int[uniqueTables.size()];
        for (int i = 0; i < uniqueTables.size(); i++) {
            propOffset[i] = propData.size();
            List<int[]> rs = uniqueTables.get(i);
            propCount[i] = rs.size();
            for (int[] r : rs) { propData.add(r[0]); propData.add(r[1]); }
        }

        // Alias -> table id.
        LinkedHashMap<String, Integer> propAliases = new LinkedHashMap<>();
        String[][] aliasGroups = {
            {"ALPHA","BIN_ALPHABETIC","ALPHABETIC","ISALPHABETIC","JAVAALPHABETIC"},
            {"UPPER","BIN_UPPERCASE","UPPERCASE","ISUPPERCASE","ISUPPER","JAVAUPPERCASE"},
            {"LOWER","BIN_LOWERCASE","LOWERCASE","ISLOWERCASE","ISLOWER","JAVALOWERCASE"},
            {"DIGIT","POSIX_DIGIT","D","ISDIGIT","JAVADIGIT"},
            {"ALNUM","POSIX_ALNUM","ALPHANUMERIC","ISALNUM"},
            {"SPACE","BIN_WHITE_SPACE","WHITESPACE","ISWHITESPACE","ISSPACE","ISWHITE_SPACE"},
            {"JAVAWHITESPACE","JAVA_WHITESPACE"},
            {"JAVASPACECHAR","JAVA_SPACECHAR"},
            {"PUNCT","BIN_PUNCTUATION","PUNCTUATION","ISPUNCT","ISPUNCTUATION"},
            {"XDIGIT","BIN_HEX_DIGIT","HEXDIGIT","HEX_DIGIT","ISXDIGIT","ISHEXDIGIT","ISHEX_DIGIT"},
            {"ASCII","BIN_ASCII"},
            {"WORD","BIN_WORD","ISWORD"},
            {"GRAPH","POSIX_GRAPH","ISGRAPH"},
            {"PRINT","POSIX_PRINT","ISPRINT"},
            {"BLANK","POSIX_BLANK","ISBLANK"},
            {"CNTRL","BIN_CONTROL","ISCNTRL","ISCONTROL"},
            {"JOINCONTROL","BIN_JOIN_CONTROL","JOIN_CONTROL","ISJOINCONTROL","ISJOIN_CONTROL"},
            {"JAVAMIRRORED","JAVA_MIRRORED","ISJAVAMIRRORED"},
            {"IDEOGRAPHIC","BIN_IDEOGRAPHIC","ISIDEOGRAPHIC","JAVAIDEOGRAPHIC"},
            {"LETTER","BIN_LETTER","ISLETTER","JAVALETTER"},
            {"TITLECASE","BIN_TITLECASE","ISTITLECASE","JAVATITLECASE"},
            {"ASSIGNED","BIN_ASSIGNED","ISASSIGNED","JAVADEFINED"},
            {"NONCHARACTERCODEPOINT","BIN_NONCHARACTER_CODE_POINT","NONCHARACTER_CODE_POINT",
             "ISNONCHARACTERCODEPOINT","ISNONCHARACTER_CODE_POINT"},
            {"EMOJI","BIN_EMOJI","ISEMOJI"},
            {"EMOJIPRESENTATION","BIN_EMOJI_PRESENTATION","EMOJI_PRESENTATION","ISEMOJIPRESENTATION"},
            {"EMOJIMODIFIER","BIN_EMOJI_MODIFIER","EMOJI_MODIFIER","ISEMOJIMODIFIER"},
            {"EMOJIMODIFIERBASE","BIN_EMOJI_MODIFIER_BASE","EMOJI_MODIFIER_BASE","ISEMOJIMODIFIERBASE"},
            {"EMOJICOMPONENT","BIN_EMOJI_COMPONENT","EMOJI_COMPONENT","ISEMOJICOMPONENT"},
            {"EXTENDEDPICTOGRAPHIC","BIN_EXTENDED_PICTOGRAPHIC","EXTENDED_PICTOGRAPHIC",
             "ISEXTENDEDPICTOGRAPHIC"},
            {"JAVALETTERORDIGIT","JAVA_LETTERORDIGIT"},
            {"JAVAJAVAIDENTIFIERSTART","JAVA_JAVAIDENTIFIERSTART"},
            {"JAVAJAVAIDENTIFIERPART","JAVA_JAVAIDENTIFIERPART"},
            {"JAVAUNICODEIDENTIFIERSTART","JAVA_UNICODEIDENTIFIERSTART"},
            {"JAVAUNICODEIDENTIFIERPART","JAVA_UNICODEIDENTIFIERPART"},
            {"JAVAIDENTIFIERIGNORABLE","JAVA_IDENTIFIERIGNORABLE"},
            {"JAVAISOCONTROL","JAVA_ISOCONTROL"},
            {"LD","JAVA_LD"},
            {"L1","JAVA_L1"},
            {"ALL","JAVA_ALL"}
        };
        for (String[] g : aliasGroups) {
            Integer id = sourceTable.get(g[1]);
            if (id == null) throw new RuntimeException("missing source " + g[1]);
            for (int i = 0; i < g.length; i++) {
                if (i == 1) continue; // source predicate key, not a property alias
                propAliases.put(g[i], id);
            }
        }
        // ASI/IsASCII aliases.
        propAliases.put("ISASCII", sourceTable.get("BIN_ASCII"));

        // Full Unicode case folding (Unicode 15.0 CaseFolding.txt, statuses C and F).
        String unicodeDir = args.length > 0 ? args[0] : "slt/fixtures/unicode";
        TreeMap<Integer, List<Integer>> fullFold = new TreeMap<>();
        for (String line : Files.readAllLines(Paths.get(unicodeDir, "CaseFolding-15.0.0.txt"))) {
            int hash = line.indexOf('#');
            if (hash >= 0) line = line.substring(0, hash);
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split(";");
            int cp = Integer.parseInt(parts[0].trim(), 16);
            String status = parts[1].trim();
            if (!status.equals("C") && !status.equals("F")) continue;
            String[] toks = parts[2].trim().split("\\s+");
            List<Integer> dst = new ArrayList<>();
            for (String tok : toks) dst.add(Integer.parseInt(tok, 16));
            if (status.equals("F") || !fullFold.containsKey(cp)) fullFold.put(cp, dst);
        }
        List<Integer> foldIndex = new ArrayList<>();
        List<Integer> foldData = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> e : fullFold.entrySet()) {
            foldIndex.add(e.getKey());
            foldIndex.add(foldData.size());
            foldIndex.add(e.getValue().size());
            foldData.addAll(e.getValue());
        }

        // Script_Extensions (Unicode 15.0 ScriptExtensions.txt). Unlisted code points
        // fall back to their single Script property value.
        TreeMap<Integer, Integer> scxSetByCp = new TreeMap<>();
        List<List<Integer>> scxSets = new ArrayList<>();
        HashMap<String, Integer> scxSetIds = new HashMap<>();
        for (String line : Files.readAllLines(Paths.get(unicodeDir, "ScriptExtensions-15.0.0.txt"))) {
            int hash = line.indexOf('#');
            if (hash >= 0) line = line.substring(0, hash);
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split(";");
            String[] cpToks = parts[0].trim().split("\\s+");
            String[] scToks = parts[1].trim().split("\\s+");
            List<Integer> ids = new ArrayList<>();
            for (String code : scToks) {
                Integer sid = scriptNames.get(norm(code));
                if (sid == null) throw new RuntimeException("unknown guard script " + code);
                if (!ids.contains(sid)) ids.add(sid);
            }
            Collections.sort(ids);
            String key = ids.toString();
            Integer setId = scxSetIds.get(key);
            if (setId == null) {
                setId = scxSets.size();
                scxSetIds.put(key, setId);
                scxSets.add(ids);
            }
            for (String tok : cpToks) {
                int start, end;
                int dots = tok.indexOf("..");
                if (dots >= 0) {
                    start = Integer.parseInt(tok.substring(0, dots), 16);
                    end = Integer.parseInt(tok.substring(dots + 2), 16);
                } else {
                    start = end = Integer.parseInt(tok, 16);
                }
                for (int cp = start; cp <= end; cp++) scxSetByCp.put(cp, setId);
            }
        }
        List<Integer> scxData = new ArrayList<>();
        Integer curStart = null, curEnd = null, curSet = null;
        for (Map.Entry<Integer, Integer> e : scxSetByCp.entrySet()) {
            int cp = e.getKey(), set = e.getValue();
            if (curStart == null) {
                curStart = cp; curEnd = cp; curSet = set;
            } else if (set == curSet && cp == curEnd + 1) {
                curEnd = cp;
            } else {
                scxData.add(curStart); scxData.add(curEnd); scxData.add(curSet);
                curStart = cp; curEnd = cp; curSet = set;
            }
        }
        if (curStart != null) {
            scxData.add(curStart); scxData.add(curEnd); scxData.add(curSet);
        }
        List<Integer> scxSetMeta = new ArrayList<>();
        List<Integer> scxSetData = new ArrayList<>();
        for (List<Integer> ids : scxSets) {
            scxSetMeta.add(scxSetData.size());
            scxSetMeta.add(ids.size());
            scxSetData.addAll(ids);
        }

        // Emit Blood file.
        StringBuilder sb = new StringBuilder();
        sb.append("/// Unicode property, case-folding and Script_Extensions tables generated\n");
        sb.append("/// from JDK 21 Unicode data and Unicode 15.0 CaseFolding/ScriptExtensions.\n");
        sb.append("/// Generated by slt/fixtures/GenUnicodeTables.java; do not edit by hand.\n");
        sb.append("namespace lealone.slt;\n\n");
        emitArray(sb, "RXU_CAT_DATA", catData);
        emitArray(sb, "RXU_SCRIPT_DATA", scriptData);
        emitArray(sb, "RXU_BLOCK_DATA", blockData);
        emitArray(sb, "RXU_PROP_DATA", propData);
        emitArray(sb, "RXU_FOLD_INDEX", foldIndex);
        emitArray(sb, "RXU_FOLD_DATA", foldData);
        emitArray(sb, "RXU_SCX_DATA", scxData);
        emitArray(sb, "RXU_SCX_SET_META", scxSetMeta);
        emitArray(sb, "RXU_SCX_SET_DATA", scxSetData);

        sb.append("priv fn rx_u_bsearch3(data: [u32], n: u64, c: u32) -> u64 {\n");
        sb.append("    let lo = 0u64\n");
        sb.append("    let hi = n\n");
        sb.append("    while lo < hi {\n");
        sb.append("        let mid = (lo + hi) / 2u64\n");
        sb.append("        let base = mid * 3u64\n");
        sb.append("        if c < data[base] {\n");
        sb.append("            hi = mid\n");
        sb.append("        } else if c > data[base + 1u64] {\n");
        sb.append("            lo = mid + 1u64\n");
        sb.append("        } else {\n");
        sb.append("            return data[base + 2u64].to_u64()\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    u64.MAX\n");
        sb.append("}\n\n");

        sb.append("priv fn rx_u_bsearch2(data: [u32], offset: u64, count: u64, c: u32) -> bool {\n");
        sb.append("    let lo = 0u64\n");
        sb.append("    let hi = count\n");
        sb.append("    while lo < hi {\n");
        sb.append("        let mid = (lo + hi) / 2u64\n");
        sb.append("        let base = offset + mid * 2u64\n");
        sb.append("        if c < data[base] {\n");
        sb.append("            hi = mid\n");
        sb.append("        } else if c > data[base + 1u64] {\n");
        sb.append("            lo = mid + 1u64\n");
        sb.append("        } else {\n");
        sb.append("            return true\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    false\n");
        sb.append("}\n\n");

        // Category lookup.
        sb.append("pub fn rx_unicode_gc_code(c: u32) -> u64 {\n");
        sb.append("    rx_u_bsearch3(RXU_CAT_DATA, ").append(catData.size() / 3).append("u64, c)\n");
        sb.append("}\n\n");
        sb.append("priv fn rx_u_cat_mask(nm: str) -> u64 {\n");
        for (Map.Entry<String, Long> e : new TreeMap<>(catAliases).entrySet()) {
            sb.append("    if nm == \"").append(e.getKey()).append("\" { return ").append(e.getValue()).append("u64 }\n");
        }
        sb.append("    0u64\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_gc_count() -> u64 { 30u64 }\n\n");
        sb.append("pub fn rx_unicode_gc_name(code: u64) -> str {\n");
        for (int i = 0; i < shortCats.length; i++) {
            sb.append("    if code == ").append(i).append("u64 { return \"").append(shortCats[i]).append("\" }\n");
        }
        sb.append("    \"\"\n}\n\n");
        LinkedHashMap<String, Integer> gcAliasDummy = new LinkedHashMap<>();
        for (String an : new TreeMap<>(catAliases).keySet()) gcAliasDummy.put(an, 0);
        emitNameIndex(sb, "gc", gcAliasDummy);
        sb.append("pub fn rx_unicode_gc_match(nm: str, c: u32) -> Option<bool> {\n");
        sb.append("    let mask = rx_u_cat_mask(nm)\n");
        sb.append("    if mask == 0u64 { return Option.None }\n");
        sb.append("    let code = rx_unicode_gc_code(c)\n");
        sb.append("    if code == u64.MAX { return Option.Some(false) }\n");
        sb.append("    Option.Some((mask & (1u64 << code.to_u32())) != 0u64)\n");
        sb.append("}\n\n");

        // Script lookup.
        sb.append("pub fn rx_unicode_script_code(c: u32) -> u64 {\n");
        sb.append("    rx_u_bsearch3(RXU_SCRIPT_DATA, ").append(scriptData.size() / 3).append("u64, c)\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_script_code_of(nm: str) -> Option<u64> {\n");
        for (Map.Entry<String, Integer> e : scriptNamesSorted.entrySet()) {
            sb.append("    if nm == \"").append(e.getKey()).append("\" { return Option.Some(").append(e.getValue()).append("u64) }\n");
        }
        sb.append("    Option.None\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_script_count() -> u64 { ").append(Character.UnicodeScript.values().length).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_script_name(id: u64) -> str {\n");
        for (Character.UnicodeScript sc : Character.UnicodeScript.values()) {
            sb.append("    if id == ").append(sc.ordinal()).append("u64 { return \"").append(norm(sc.name())).append("\" }\n");
        }
        sb.append("    \"\"\n}\n\n");
        LinkedHashMap<String, Integer> scriptAliasesMap = new LinkedHashMap<>(scriptNamesSorted);
        emitNameIdIndex(sb, "script", scriptAliasesMap);
        sb.append("pub fn rx_unicode_script_match(nm: str, c: u32) -> bool {\n");
        sb.append("    match rx_unicode_script_code_of(nm) {\n");
        sb.append("        Option.Some(id) => {\n");
        sb.append("            let code = rx_unicode_script_code(c)\n");
        sb.append("            code != u64.MAX && code == id\n");
        sb.append("        },\n");
        sb.append("        Option.None => false,\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        // Block lookup.
        sb.append("pub fn rx_unicode_block_code(c: u32) -> u64 {\n");
        sb.append("    rx_u_bsearch3(RXU_BLOCK_DATA, ").append(blockData.size() / 3).append("u64, c)\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_block_code_of(nm: str) -> Option<u64> {\n");
        for (Map.Entry<String, Integer> e : blockNamesSorted.entrySet()) {
            sb.append("    if nm == \"").append(e.getKey()).append("\" { return Option.Some(").append(e.getValue()).append("u64) }\n");
        }
        sb.append("    Option.None\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_block_count() -> u64 { ").append(blocks.size()).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_block_name(id: u64) -> str {\n");
        for (int i = 0; i < blocks.size(); i++) {
            sb.append("    if id == ").append(i).append("u64 { return \"").append(norm(blocks.get(i).toString())).append("\" }\n");
        }
        sb.append("    \"\"\n}\n\n");
        LinkedHashMap<String, Integer> blockAliasesMap = new LinkedHashMap<>(blockNamesSorted);
        emitNameIdIndex(sb, "block", blockAliasesMap);
        sb.append("pub fn rx_unicode_block_match(nm: str, c: u32) -> bool {\n");
        sb.append("    match rx_unicode_block_code_of(nm) {\n");
        sb.append("        Option.Some(id) => rx_unicode_block_code(c) == id,\n");
        sb.append("        Option.None => false,\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        // Full case folding lookup.
        sb.append("priv fn rx_u_fold_lookup(c: u32) -> u64 {\n");
        sb.append("    let lo = 0u64\n");
        sb.append("    let hi = ").append(fullFold.size()).append("u64\n");
        sb.append("    while lo < hi {\n");
        sb.append("        let mid = (lo + hi) / 2u64\n");
        sb.append("        let base = mid * 3u64\n");
        sb.append("        if c < RXU_FOLD_INDEX[base] {\n");
        sb.append("            hi = mid\n");
        sb.append("        } else if c > RXU_FOLD_INDEX[base] {\n");
        sb.append("            lo = mid + 1u64\n");
        sb.append("        } else {\n");
        sb.append("            return mid\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    u64.MAX\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_append(mut out: Vec<u32>, c: u32) -> () {\n");
        sb.append("    let idx = rx_u_fold_lookup(c)\n");
        sb.append("    if idx == u64.MAX {\n");
        sb.append("        out.push(c)\n");
        sb.append("    } else {\n");
        sb.append("        let base = idx * 3u64\n");
        sb.append("        let off = RXU_FOLD_INDEX[base + 1u64].to_u64()\n");
        sb.append("        let len = RXU_FOLD_INDEX[base + 2u64].to_u64()\n");
        sb.append("        let i = 0u64\n");
        sb.append("        while i < len {\n");
        sb.append("            out.push(RXU_FOLD_DATA[off + i])\n");
        sb.append("            i += 1u64\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_len(c: u32) -> u64 {\n");
        sb.append("    let idx = rx_u_fold_lookup(c)\n");
        sb.append("    if idx == u64.MAX { 1u64 } else { RXU_FOLD_INDEX[idx * 3u64 + 2u64].to_u64() }\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_cp_at(c: u32, i: u64) -> u32 {\n");
        sb.append("    let idx = rx_u_fold_lookup(c)\n");
        sb.append("    if idx == u64.MAX {\n");
        sb.append("        c\n");
        sb.append("    } else {\n");
        sb.append("        let base = idx * 3u64\n");
        sb.append("        let off = RXU_FOLD_INDEX[base + 1u64].to_u64()\n");
        sb.append("        RXU_FOLD_DATA[off + i]\n");
        sb.append("    }\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_entry_count() -> u64 { ").append(fullFold.size()).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_fold_entry_cp(i: u64) -> u32 {\n");
        sb.append("    RXU_FOLD_INDEX[i * 3u64]\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_entry_len(i: u64) -> u64 {\n");
        sb.append("    RXU_FOLD_INDEX[i * 3u64 + 2u64].to_u64()\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_entry_cp_at(i: u64, j: u64) -> u32 {\n");
        sb.append("    let off = RXU_FOLD_INDEX[i * 3u64 + 1u64].to_u64()\n");
        sb.append("    RXU_FOLD_DATA[off + j]\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_fold_match_at(seq: Vec<u32>, at: u64, c: u32) -> u64 {\n");
        sb.append("    let idx = rx_u_fold_lookup(c)\n");
        sb.append("    if idx == u64.MAX {\n");
        sb.append("        if at < seq.len() && seq[at] == c { at + 1u64 } else { u64.MAX }\n");
        sb.append("    } else {\n");
        sb.append("        let base = idx * 3u64\n");
        sb.append("        let off = RXU_FOLD_INDEX[base + 1u64].to_u64()\n");
        sb.append("        let len = RXU_FOLD_INDEX[base + 2u64].to_u64()\n");
        sb.append("        if at + len > seq.len() { return u64.MAX }\n");
        sb.append("        let j = 0u64\n");
        sb.append("        while j < len {\n");
        sb.append("            if seq[at + j] != RXU_FOLD_DATA[off + j] { return u64.MAX }\n");
        sb.append("            j += 1u64\n");
        sb.append("        }\n");
        sb.append("        at + len\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        // Script_Extensions lookup.
        sb.append("pub fn rx_unicode_scx_of(c: u32) -> u64 {\n");
        sb.append("    rx_u_bsearch3(RXU_SCX_DATA, ").append(scxData.size() / 3).append("u64, c)\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_has(c: u32, script_id: u64) -> bool {\n");
        sb.append("    let set = rx_unicode_scx_of(c)\n");
        sb.append("    if set == u64.MAX { return rx_unicode_script_code(c) == script_id }\n");
        sb.append("    let base = set * 2u64\n");
        sb.append("    let off = RXU_SCX_SET_META[base].to_u64()\n");
        sb.append("    let cnt = RXU_SCX_SET_META[base + 1u64].to_u64()\n");
        sb.append("    let i = 0u64\n");
        sb.append("    while i < cnt {\n");
        sb.append("        if RXU_SCX_SET_DATA[off + i].to_u64() == script_id { return true }\n");
        sb.append("        i += 1u64\n");
        sb.append("    }\n");
        sb.append("    false\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_match(nm: str, c: u32) -> bool {\n");
        sb.append("    match rx_unicode_script_code_of(nm) {\n");
        sb.append("        Option.Some(id) => rx_unicode_scx_has(c, id),\n");
        sb.append("        Option.None => false,\n");
        sb.append("    }\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_set_count() -> u64 { ").append(scxSets.size()).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_scx_explicit_range_count() -> u64 { ").append(scxData.size() / 3).append("u64 }\n\n");
        sb.append("pub fn rx_unicode_scx_set_script_count(set: u64) -> u64 {\n");
        sb.append("    if set >= ").append(scxSets.size()).append("u64 { return 0u64 }\n");
        sb.append("    RXU_SCX_SET_META[set * 2u64 + 1u64].to_u64()\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_set_script(set: u64, idx: u64) -> u64 {\n");
        sb.append("    if set >= ").append(scxSets.size()).append("u64 { return u64.MAX }\n");
        sb.append("    let off = RXU_SCX_SET_META[set * 2u64].to_u64()\n");
        sb.append("    let cnt = RXU_SCX_SET_META[set * 2u64 + 1u64].to_u64()\n");
        sb.append("    if idx >= cnt { return u64.MAX }\n");
        sb.append("    RXU_SCX_SET_DATA[off + idx].to_u64()\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_range_start(i: u64) -> u32 {\n");
        sb.append("    RXU_SCX_DATA[i * 3u64]\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_range_end(i: u64) -> u32 {\n");
        sb.append("    RXU_SCX_DATA[i * 3u64 + 1u64]\n");
        sb.append("}\n\n");
        sb.append("pub fn rx_unicode_scx_range_set(i: u64) -> u64 {\n");
        sb.append("    RXU_SCX_DATA[i * 3u64 + 2u64].to_u64()\n");
        sb.append("}\n\n");

        // Property lookup grouped by table id.
        TreeMap<Integer, List<String>> propGroups = new TreeMap<>();
        for (Map.Entry<String, Integer> e : propAliases.entrySet()) {
            propGroups.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
        }
        LinkedHashMap<String, Integer> propAliasDummy = new LinkedHashMap<>();
        for (String an : new TreeSet<>(propAliases.keySet())) propAliasDummy.put(an, 0);
        emitNameIndex(sb, "prop", propAliasDummy);
        sb.append("pub fn rx_unicode_binary_prop_opt(nm: str, c: u32) -> Option<bool> {\n");
        for (Map.Entry<Integer, List<String>> e : propGroups.entrySet()) {
            int id = e.getKey();
            List<String> names = new ArrayList<>(e.getValue());
            Collections.sort(names);
            sb.append("    if ");
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) sb.append(" || ");
                sb.append("nm == \"").append(names.get(i)).append("\"");
            }
            sb.append(" { return Option.Some(rx_u_bsearch2(RXU_PROP_DATA, ")
              .append(propOffset[id]).append("u64, ").append(propCount[id]).append("u64, c)) }\n");
        }
        sb.append("    Option.None\n");
        sb.append("}\n");
        System.out.print(sb.toString());
        System.err.println("categories=" + (catData.size() / 3)
            + " scripts=" + (scriptData.size() / 3)
            + " blocks=" + (blockData.size() / 3)
            + " propTables=" + uniqueTables.size()
            + " propRanges=" + (propData.size() / 2)
            + " scriptAliases=" + scriptNamesSorted.size()
            + " blockAliases=" + blockNamesSorted.size()
            + " propAliases=" + propAliases.size()
            + " foldEntries=" + fullFold.size()
            + " foldData=" + foldData.size()
            + " scxSets=" + scxSets.size()
            + " scxRanges=" + (scxData.size() / 3)
            + " scxCps=" + scxSetByCp.size());
    }
}
