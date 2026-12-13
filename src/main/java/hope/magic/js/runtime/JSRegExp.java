package hope.magic.js.runtime;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public class JSRegExp extends JSObject {
	public static JSObject createRegExpPrototype(JSObject objectProto) {
		JSObject proto = new JSObject(objectProto);
		proto.put("test", JSContext.makeMethod("test", 1, (cx, thisObj, args) -> {
			if (thisObj instanceof JSRegExp r) {
				String str = args.length > 0 && args[0] != null ? JSOps.toStr(args[0]) : "";
				return r.test(str);
			}
			throw JSContext.makeTypeError("Method RegExp.prototype.test called on incompatible receiver");
		}));
		proto.put("exec", JSContext.makeMethod("exec", 1, (cx, thisObj, args) -> {
			if (thisObj instanceof JSRegExp r) {
				String str = args.length > 0 && args[0] != null ? JSOps.toStr(args[0]) : "";
				return r.exec(str);
			}
			throw JSContext.makeTypeError("Method RegExp.prototype.exec called on incompatible receiver");
		}));
		proto.put("compile", JSContext.makeMethod("compile", 2, (cx, thisObj, args) -> {
			if (!(thisObj instanceof JSRegExp regex)) {
				throw JSContext.makeTypeError("RegExp.prototype.compile called on incompatible receiver");
			}
			Object patternArg = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
			Object flagsArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
			if (patternArg instanceof JSRegExp source) {
				if (flagsArg != JSUndefined.INSTANCE) {
					throw JSContext.makeTypeError("Cannot supply flags when constructing one RegExp from another");
				}
				if (!source.isGlobal() && regex.isGlobal()) {
					throw JSContext.makeTypeError("Cannot supply flags when constructing one RegExp from another");
				}
				regex.recompile(source.getPattern(), source.getFlags());
				return regex;
			}
			String pattern = patternArg == JSUndefined.INSTANCE ? "" : JSOps.toStr(patternArg);
			String flags = flagsArg == JSUndefined.INSTANCE ? "" : JSOps.toStr(flagsArg);
			regex.recompile(pattern, flags);
			return regex;
		}));
		proto.put("toString", JSContext.makeMethod("toString", 0, (cx, thisObj, args) -> {
			if (!(thisObj instanceof JSObject r)) {
				throw JSContext.makeTypeError("Method RegExp.prototype.toString called on incompatible receiver");
			}
			String srcStr = JSOps.toStr(r.get("source"));
			String flagsStr = JSOps.toStr(r.get("flags"));
			return "/" + srcStr + "/" + flagsStr;
		}));
		return proto;
	}

	public static final JSObject REGEXP_PROTOTYPE = JSContext.createNeutralRegExpPrototype();

	private String pattern;
	private String flags;
	private Pattern compiledPattern;
	private boolean global;
	private boolean ignoreCase;
	private boolean multiline;
	private boolean dotAll;
	private boolean unicode;
	private int lastIndex = 0;
	private boolean lastIndexWritable = true;

	public JSRegExp(String pattern, String flags) {
		super(JSContext.currentRegExpPrototype());
		this.pattern = pattern == null ? "" : pattern;
		this.flags = flags == null ? "" : flags;
		compileInternal();
	}

	/** Annex B B.2.4 RegExp.prototype.compile：原地重新编译（保留对象身份）。 */
	public void recompile(String newPattern, String newFlags) {
		this.pattern = newPattern == null ? "" : newPattern;
		this.flags = newFlags == null ? "" : newFlags;
		this.lastIndex = 0;
		compileInternal();
	}

	private void compileInternal() {
		boolean g = false, i = false, m = false, s = false, u = false, y = false, d = false, v = false;
		int javaFlags = 0;

		for (int k = 0; k < this.flags.length(); k++) {
			char ch = this.flags.charAt(k);
			switch (ch) {
				case 'g' -> { if (g) throw JSContext.makeSyntaxError("Duplicate RegExp flag: g"); g = true; }
				case 'i' -> { if (i) throw JSContext.makeSyntaxError("Duplicate RegExp flag: i"); i = true; javaFlags |= Pattern.CASE_INSENSITIVE; }
				case 'm' -> { if (m) throw JSContext.makeSyntaxError("Duplicate RegExp flag: m"); m = true; javaFlags |= Pattern.MULTILINE; }
				case 's' -> { if (s) throw JSContext.makeSyntaxError("Duplicate RegExp flag: s"); s = true; javaFlags |= Pattern.DOTALL; }
				case 'u' -> { if (u) throw JSContext.makeSyntaxError("Duplicate RegExp flag: u"); u = true; javaFlags |= (Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS); }
				case 'y' -> { if (y) throw JSContext.makeSyntaxError("Duplicate RegExp flag: y"); y = true; }
				case 'd' -> { if (d) throw JSContext.makeSyntaxError("Duplicate RegExp flag: d"); d = true; }
				case 'v' -> { if (v) throw JSContext.makeSyntaxError("Duplicate RegExp flag: v"); v = true; javaFlags |= (Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS); }
				default -> throw JSContext.makeSyntaxError("Invalid RegExp flag: " + ch);
			}
		}
		this.global = g;
		this.ignoreCase = i;
		this.multiline = m;
		this.dotAll = s;
		this.unicode = u;
		try {
			this.compiledPattern = Pattern.compile(UnicodePropertyEscapes.translate(this.pattern, u || v), javaFlags);
		} catch (PatternSyntaxException e) {
			throw JSContext.makeSyntaxError("Invalid regular expression: " + e.getMessage());
		}
	}

	public boolean test(String str) {
		if (str == null) str = "null";
		if (!global) {
			return compiledPattern.matcher(str).find();
		}
		Matcher matcher = compiledPattern.matcher(str);
		if (lastIndex >= str.length()) {
			lastIndex = 0;
			return false;
		}
		if (matcher.find(lastIndex)) {
			lastIndex = matcher.end();
			return true;
		} else {
			lastIndex = 0;
			return false;
		}
	}

	public Object exec(String str) {
		if (str == null) str = "null";
		Matcher matcher = compiledPattern.matcher(str);
		int searchStart = global ? lastIndex : 0;
		if (searchStart > str.length()) {
			if (global) lastIndex = 0;
			return null;
		}
		if (matcher.find(searchStart)) {
			JSArray result = new JSArray();
			result.push(matcher.group(0));
			for (int i = 1; i <= matcher.groupCount(); i++) {
				String g = matcher.group(i);
				result.push(g);
			}
			result.put("index", (double) matcher.start());
			result.put("input", str);
			JSContext.updateLegacyRegExpState(matcher, str);
			if (global) {
				lastIndex = matcher.end();
			}
			return result;
		} else {
			if (global) lastIndex = 0;
			return null;
		}
	}

	public int getLastIndex() {
		return lastIndex;
	}

	public void setLastIndex(int lastIndex) {
		this.lastIndex = lastIndex;
	}

	public Pattern getCompiledPattern() {
		return compiledPattern;
	}

	public String getPattern() {
		return pattern;
	}

	public String getFlags() {
		return flags;
	}

	public boolean isGlobal() {
		return global;
	}

	public boolean isIgnoreCase() {
		return ignoreCase;
	}

	public boolean isMultiline() {
		return multiline;
	}

	public boolean isDotAll() {
		return dotAll;
	}

	public boolean isUnicode() {
		return unicode;
	}

	@Override
	public Object get(String key) {
		if ("source".equals(key)) return pattern;
		if ("flags".equals(key)) {
			// 先尊重用户通过 defineProperty 覆盖的 own "flags"（Test262 matchAll/flags-undefined-throws）
			if (hasOwnProperty("flags")) return super.get("flags");
			return flags;
		}
		if ("global".equals(key)) return global;
		if ("ignoreCase".equals(key)) return ignoreCase;
		if ("multiline".equals(key)) return multiline;
		if ("dotAll".equals(key)) return dotAll;
		if ("unicode".equals(key)) return unicode;
		if ("lastIndex".equals(key)) return (double) lastIndex;
		return super.get(key);
	}

	@Override
	public void freeze() {
		super.freeze();
		this.lastIndexWritable = false;
	}

	@Override
	public boolean isFrozen() {
		return !this.lastIndexWritable && super.isFrozen();
	}

	@Override
	public void put(String key, Object value) {
		if ("lastIndex".equals(key)) {
			if (!this.lastIndexWritable) return;
			this.lastIndex = JSOps.toInt(value);
			return;
		}
		super.put(key, value);
	}

	@Override
	public void putStrict(String key, Object value) {
		if ("lastIndex".equals(key)) {
			if (!this.lastIndexWritable) {
				throw JSContext.makeTypeError("Cannot assign to read only property 'lastIndex' of object '[object RegExp]'");
			}
			this.lastIndex = JSOps.toInt(value);
			return;
		}
		super.putStrict(key, value);
	}

	@Override
	public String toString() {
		return "/" + pattern + "/" + flags;
	}
}
