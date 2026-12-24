package io.github.bubbletea007.ji.codemode;

/**
 * Package-private JavaScript prelude evaluated inside each isolated {@code codemode} VM before
 * user code executes.
 *
 * <p>Freezes built-in prototypes (with override-mistake-safe accessors so ordinary {@code Error}
 * subclasses work), captures trusted intrinsics, constructs {@code tools} (with identifier,
 * MCP namespace, and unambiguous case/punctuation fallbacks), {@code ALL_TOOLS}, {@code api()},
 * {@code text()}, {@code image()}, {@code console.*}, {@code store()}/{@code load()}, and
 * {@code exit()}.
 */
final class CodeModePrelude {
    private CodeModePrelude() {}

    static final String SOURCE = """
            (function (bridge, toolsJson, storeJson, limitsJson) {
                "use strict";

                // Strip any inert GraalJS host/shell globals before freezing the realm.
                for (const hostKey of [
                    "Java", "Packages", "Polyglot", "Graal", "java", "javax", "org", "com", "edu", "net",
                    "print", "printErr", "load", "loadWithNewGlobal", "quit", "exit", "read", "readbuffer", "readline"
                ]) {
                    try { delete globalThis[hostKey]; } catch (ignored) {}
                }

                (function lockdown() {
                    const OVERRIDABLE = new Set([
                        "constructor", "name", "message", "toString", "toLocaleString", "valueOf", "toJSON"
                    ]);
                    const seen = new Set();
                    const queue = [];
                    const add = (value) => {
                        if ((typeof value === "object" && value !== null) || typeof value === "function") {
                            if (!seen.has(value)) {
                                seen.add(value);
                                queue.push(value);
                            }
                        }
                    };

                    function allowOverride(object, key, value, enumerable) {
                        const desc = Object.getOwnPropertyDescriptor({
                            get accessor() { return value; },
                            set accessor(next) {
                                if (this === object) {
                                    throw new TypeError("Cannot assign to read only property '" + String(key) + "' of a built-in");
                                }
                                if ((typeof this !== "object" || this === null) && typeof this !== "function") return;
                                Object.defineProperty(this, key, {
                                    value: next, writable: true, enumerable: true, configurable: true
                                });
                            }
                        }, "accessor");
                        Object.defineProperty(object, key, {
                            get: desc.get, set: desc.set, enumerable, configurable: false
                        });
                        add(desc.get);
                        add(desc.set);
                    }

                    for (const key of Reflect.ownKeys(globalThis)) {
                        const d = Object.getOwnPropertyDescriptor(globalThis, key);
                        if (!d) continue;
                        add(d.value);
                        add(d.get);
                        add(d.set);
                        if ("value" in d && d.configurable) {
                            Object.defineProperty(globalThis, key, { writable: false, configurable: false });
                        }
                    }
                    add(Object.getPrototypeOf(function* () {}));
                    add(Object.getPrototypeOf(async function () {}));
                    add(Object.getPrototypeOf(async function* () {}));
                    add(Object.getPrototypeOf(Int8Array));
                    add(Object.getPrototypeOf([][Symbol.iterator]()));
                    add(Object.getPrototypeOf(new Map()[Symbol.iterator]()));
                    add(Object.getPrototypeOf(new Set()[Symbol.iterator]()));
                    add(Object.getPrototypeOf(""[Symbol.iterator]()));

                    add(globalThis);
                    while (queue.length > 0) {
                        const obj = queue.pop();
                        add(Object.getPrototypeOf(obj));
                        const descriptors = Object.getOwnPropertyDescriptors(obj);
                        for (const key of Reflect.ownKeys(descriptors)) {
                            const d = descriptors[key];
                            if ("value" in d) {
                                add(d.value);
                                if (d.writable && d.configurable && (obj === Object.prototype || OVERRIDABLE.has(key))) {
                                    allowOverride(obj, key, d.value, d.enumerable);
                                }
                            } else {
                                add(d.get);
                                add(d.set);
                            }
                        }
                        Object.freeze(obj);
                    }
                })();

                const stringify = JSON.stringify;
                const parse = JSON.parse;
                const PromiseCtor = Promise;
                const ErrorCtor = Error;
                const TypeErrorCtor = TypeError;
                const RangeErrorCtor = RangeError;
                const MapCtor = Map;
                const SetCtor = Set;
                const ArrayIsArray = Array.isArray;
                const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;

                const limits = parse(limitsJson);
                const toolEntries = parse(toolsJson);
                const initialStore = parse(storeJson);

                const pending = new MapCtor();
                let nextCallId = 1;
                let finished = false;
                let outputChars = 0;
                let outputImageChars = 0;
                let outputItems = 0;
                const maxImageChars = Math.max(limits.maxOutputChars * 16, 8 * 1024 * 1024);
                const EXIT = Object.freeze({ __ji_exit: true });

                const storeMap = new MapCtor();
                let storeTotalChars = 0;
                const storeSetKeys = new SetCtor();
                const storeDeletedKeys = new SetCtor();
                for (const k of Object.keys(initialStore)) {
                    const serialized = stringify(initialStore[k]);
                    if (serialized !== undefined) {
                        storeMap.set(k, serialized);
                        storeTotalChars += serialized.length;
                    }
                }

                function recordOutputBudget(chars) {
                    if (outputItems + 1 > limits.maxOutputItems) {
                        throw new RangeErrorCtor("Output item limit exceeded (" + limits.maxOutputItems + ")");
                    }
                    if (outputChars + chars > limits.maxOutputChars) {
                        throw new RangeErrorCtor("Output size limit exceeded (" + limits.maxOutputChars + " chars)");
                    }
                    outputItems += 1;
                    outputChars += chars;
                }

                function recordImageBudget(chars) {
                    if (outputItems + 1 > limits.maxOutputItems) {
                        throw new RangeErrorCtor("Output item limit exceeded (" + limits.maxOutputItems + ")");
                    }
                    if (outputImageChars + chars > maxImageChars) {
                        throw new RangeErrorCtor("Image output size limit exceeded (" + maxImageChars + " chars)");
                    }
                    outputItems += 1;
                    outputImageChars += chars;
                }

                function formatValue(val) {
                    if (typeof val === "string") return val;
                    if (val === undefined) return "undefined";
                    if (val instanceof ErrorCtor) return val.stack || (val.name + ": " + val.message);
                    try {
                        const s = stringify(val);
                        return s === undefined ? String(val) : s;
                    } catch (e) {
                        return String(val);
                    }
                }

                function text(value) {
                    if (finished) return;
                    const s = formatValue(value);
                    recordOutputBudget(s.length);
                    bridge("output_text", s, false);
                }

                function makeConsoleFn(prefix) {
                    return function (...args) {
                        if (finished) return;
                        const line = (prefix ? prefix + " " : "") + args.map(formatValue).join(" ");
                        recordOutputBudget(line.length);
                        bridge("output_text", line, true);
                    };
                }

                const sandboxConsole = Object.freeze({
                    log: makeConsoleFn(""),
                    info: makeConsoleFn(""),
                    debug: makeConsoleFn("[debug]"),
                    warn: makeConsoleFn("[warn]"),
                    error: makeConsoleFn("[error]")
                });

                function image(input) {
                    if (finished) return;
                    let data = null;
                    let mimeType = null;
                    if (typeof input === "string") {
                        const match = /^data:([^;,]+);base64,([A-Za-z0-9+/=\\s]+)$/.exec(input.trim());
                        if (!match) {
                            throw new TypeErrorCtor("image() accepts a base64 data: URL or { type: 'image', data, mimeType }");
                        }
                        mimeType = match[1];
                        data = match[2].replace(/\\s+/g, "");
                    } else if (input && typeof input === "object") {
                        if (typeof input.image_url === "string") {
                            return image(input.image_url);
                        }
                        if (typeof input.data === "string" && typeof input.mimeType === "string") {
                            data = input.data;
                            mimeType = input.mimeType;
                        }
                    }
                    if (!data || !mimeType) {
                        throw new TypeErrorCtor("image() expects a base64 data: URL or { data, mimeType }");
                    }
                    recordImageBudget(data.length);
                    bridge("output_image", data, mimeType);
                }

                function store(key, value) {
                    if (finished) return;
                    if (typeof key !== "string" || key.length === 0) {
                        throw new TypeErrorCtor("store(key, value) requires a non-empty string key");
                    }
                    const prev = storeMap.get(key);
                    const prevLen = prev ? prev.length : 0;
                    if (value === undefined) {
                        if (prev !== undefined) {
                            storeMap.delete(key);
                            storeTotalChars -= prevLen;
                        }
                        storeSetKeys.delete(key);
                        storeDeletedKeys.add(key);
                        return;
                    }
                    const encoded = stringify(value);
                    if (encoded === undefined) {
                        throw new TypeErrorCtor("store() value must be JSON-serializable");
                    }
                    if (encoded.length > limits.maxStoreValueChars) {
                        throw new RangeErrorCtor("store() value exceeds max size (" + limits.maxStoreValueChars + " chars)");
                    }
                    const nextTotal = storeTotalChars - prevLen + encoded.length;
                    if (nextTotal > limits.maxStoreTotalChars) {
                        throw new RangeErrorCtor("store() total size exceeds max (" + limits.maxStoreTotalChars + " chars)");
                    }
                    storeMap.set(key, encoded);
                    storeTotalChars = nextTotal;
                    storeDeletedKeys.delete(key);
                    storeSetKeys.add(key);
                }

                function load(key) {
                    if (typeof key !== "string") return undefined;
                    const raw = storeMap.get(key);
                    return raw === undefined ? undefined : parse(raw);
                }

                function collectStoreWrites() {
                    const setObj = Object.create(null);
                    for (const k of storeSetKeys) {
                        const raw = storeMap.get(k);
                        if (raw !== undefined) setObj[k] = parse(raw);
                    }
                    const delArr = [];
                    for (const k of storeDeletedKeys) delArr.push(k);
                    return stringify({ set: setObj, deleted: delArr });
                }

                function done(ok, payloadJson, writesJson) {
                    if (finished) return;
                    finished = true;
                    bridge("done", ok, payloadJson, writesJson);
                }

                function exit(value) {
                    let encoded = "null";
                    if (value !== undefined) {
                        try {
                            const s = stringify(value);
                            encoded = s === undefined ? "null" : s;
                        } catch (e) {
                            encoded = stringify(String(value));
                        }
                    }
                    done(true, encoded, collectStoreWrites());
                    throw EXIT;
                }

                function normalizeKey(s) {
                    return String(s).toLowerCase().replace(/[^a-z0-9]/g, "");
                }

                function invokeTool(exactName, rawArgs) {
                    if (finished) {
                        return PromiseCtor.reject(new ErrorCtor("Script already finished"));
                    }
                    let argsObj = rawArgs === undefined || rawArgs === null ? {} : rawArgs;
                    if (typeof argsObj !== "object" || ArrayIsArray(argsObj)) {
                        return PromiseCtor.reject(new TypeErrorCtor("Tool '" + exactName + "' expects an arguments object"));
                    }
                    let argsJson;
                    try {
                        argsJson = stringify(argsObj);
                    } catch (e) {
                        return PromiseCtor.reject(new TypeErrorCtor("Tool arguments must be JSON-serializable: " + e.message));
                    }
                    const id = nextCallId++;
                    return new PromiseCtor((resolve, reject) => {
                        pending.set(id, { resolve, reject });
                        bridge("call", id, exactName, argsJson);
                    });
                }

                const baseTools = Object.create(null);
                const signatureByName = new MapCtor();
                const normalizedToExact = new MapCtor();
                const allToolsList = [];

                for (const entry of toolEntries) {
                    const fn = Object.freeze(function (args) {
                        return invokeTool(entry.name, args);
                    });
                    baseTools[entry.jsName] = fn;
                    baseTools[entry.name] = fn;
                    signatureByName.set(entry.name, entry.signature);
                    signatureByName.set(entry.jsName, entry.signature);
                    allToolsList.push(Object.freeze({
                        name: entry.jsName,
                        toolName: entry.name,
                        description: entry.description
                    }));
                    const norm = normalizeKey(entry.name);
                    if (!normalizedToExact.has(norm)) normalizedToExact.set(norm, entry.name);
                    else normalizedToExact.set(norm, null);
                }

                // Build nested namespace views for double-underscore MCP-style names (e.g. github__list_issues -> tools.github.list_issues)
                const nsRoot = Object.create(null);
                for (const entry of toolEntries) {
                    if (entry.name.indexOf("__") >= 0) {
                        const parts = entry.name.split("__").filter(Boolean);
                        if (parts.length >= 2) {
                            let cur = nsRoot;
                            for (let i = 0; i < parts.length - 1; i++) {
                                const seg = parts[i];
                                if (!cur[seg] || typeof cur[seg] !== "object") cur[seg] = Object.create(null);
                                cur = cur[seg];
                            }
                            cur[parts[parts.length - 1]] = baseTools[entry.name];
                        }
                    }
                }

                function wrapNamespace(obj) {
                    const normMap = new MapCtor();
                    for (const k of Object.keys(obj)) {
                        const val = obj[k];
                        if (typeof val === "object" && val !== null) obj[k] = wrapNamespace(val);
                        const nk = normalizeKey(k);
                        if (!normMap.has(nk)) normMap.set(nk, k);
                        else normMap.set(nk, null);
                    }
                    Object.freeze(obj);
                    return new Proxy(obj, {
                        get(target, prop, receiver) {
                            if (typeof prop !== "string") return Reflect.get(target, prop, receiver);
                            if (Object.prototype.hasOwnProperty.call(target, prop)) return target[prop];
                            const resolved = normMap.get(normalizeKey(prop));
                            if (resolved) return target[resolved];
                            return undefined;
                        }
                    });
                }

                const wrappedNamespaces = wrapNamespace(nsRoot);
                Object.freeze(baseTools);
                const toolsProxy = new Proxy(baseTools, {
                    get(target, prop, receiver) {
                        if (typeof prop !== "string") return Reflect.get(target, prop, receiver);
                        if (Object.prototype.hasOwnProperty.call(target, prop)) return target[prop];
                        const ns = wrappedNamespaces[prop];
                        if (ns !== undefined) return ns;
                        const resolved = normalizedToExact.get(normalizeKey(prop));
                        if (resolved) return target[resolved];
                        return undefined;
                    }
                });

                const ALL_TOOLS = Object.freeze(allToolsList);

                function api(name) {
                    if (typeof name !== "string" || !name.trim()) return "";
                    const direct = signatureByName.get(name.trim());
                    if (direct) return direct;
                    const exact = normalizedToExact.get(normalizeKey(name));
                    return exact ? (signatureByName.get(exact) || "") : "";
                }

                function serializeError(err) {
                    if (err instanceof ErrorCtor) {
                        return stringify({
                            name: err.name || "Error",
                            message: err.message || "",
                            stack: err.stack || (err.name + ": " + err.message)
                        });
                    }
                    return stringify({
                        name: "Error",
                        message: String(err),
                        stack: String(err)
                    });
                }

                function run(userCode) {
                    let fn;
                    try {
                        fn = new AsyncFunction(
                            "tools", "ALL_TOOLS", "api", "text", "image", "console", "store", "load", "exit",
                            "\\"use strict\\";\\n" + userCode
                        );
                    } catch (syntaxErr) {
                        done(false, stringify({
                            kind: "SYNTAX",
                            name: syntaxErr.name || "SyntaxError",
                            message: syntaxErr.message || String(syntaxErr),
                            stack: syntaxErr.stack || String(syntaxErr)
                        }), null);
                        return;
                    }
                    let promise;
                    try {
                        promise = fn(toolsProxy, ALL_TOOLS, api, text, image, sandboxConsole, store, load, exit);
                    } catch (syncErr) {
                        if (syncErr === EXIT) return;
                        done(false, serializeError(syncErr), null);
                        return;
                    }
                    promise.then(
                        (value) => {
                            let encoded = "null";
                            if (value !== undefined) {
                                try {
                                    const s = stringify(value);
                                    encoded = s === undefined ? "null" : s;
                                } catch (e) {
                                    encoded = stringify(String(value));
                                }
                            }
                            done(true, encoded, collectStoreWrites());
                        },
                        (err) => {
                            if (err === EXIT) return;
                            done(false, serializeError(err), null);
                        }
                    );
                }

                function settle(id, ok, payloadJson) {
                    const entry = pending.get(id);
                    if (!entry) return;
                    pending.delete(id);
                    if (ok) {
                        try {
                            entry.resolve(parse(payloadJson));
                        } catch (e) {
                            entry.resolve(payloadJson);
                        }
                    } else {
                        let msg = payloadJson;
                        try {
                            const parsed = parse(payloadJson);
                            if (parsed && typeof parsed.message === "string") msg = parsed.message;
                        } catch (ignored) {}
                        entry.reject(new ErrorCtor(msg));
                    }
                }

                function pendingCount() {
                    return pending.size;
                }

                return Object.freeze({ run, settle, pendingCount });
            })
            """;
}
