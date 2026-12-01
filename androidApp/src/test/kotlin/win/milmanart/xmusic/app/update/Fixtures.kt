package win.milmanart.xmusic.app.update

// Throwaway public test vectors for U1 (generated once, not a real key): RFC-style Ed25519 fixtures for the
// manifest tests. The signed bytes are the exact text of each *_JSON constant.

internal const val TEST_PUB = """08875043401444ba4968799ac6fdc2320b2f4ff853c51bd46ae6f1d66fce21f2"""

internal const val SHA_X = """0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627"""

internal const val VALID_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-0.1.1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"\u0422\u0435\u0441\u0442\u043e\u0432\u0430\u044f \u0441\u0431\u043e\u0440\u043a\u0430: \u043e\u0431\u043d\u043e\u0432\u043b\u0435\u043d\u0438\u0435 \u0438\u0437 \u043b\u0435\u043d\u0442\u044b \u043f\u0440\u043e\u0435\u043a\u0442\u0430.","minSdk":26}"""

internal const val VALID_SIG = """c19d42c43205a279c7a01fb1eced30e8f7f82066a9ef6a1cf5c11d575013c81c8f91773386ccc3b98be6ea7fc7b9a4de742dad321e3256240eac48b54893f405"""

internal const val EXTRA_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-0.1.1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"\u0422\u0435\u0441\u0442\u043e\u0432\u0430\u044f \u0441\u0431\u043e\u0440\u043a\u0430: \u043e\u0431\u043d\u043e\u0432\u043b\u0435\u043d\u0438\u0435 \u0438\u0437 \u043b\u0435\u043d\u0442\u044b \u043f\u0440\u043e\u0435\u043a\u0442\u0430.","minSdk":26,"channel":"stable","extra":{"a":[1,2]}}"""

internal const val EXTRA_SIG = """46ad0d36cd9c5034f21b41fe2f7b321dc4283654a70d61d7873a9775abd16d158d027050b59028c4c542a5f54c57fe598774e80abf12ad5235e952ce46768d04"""

internal const val OTHER_KEY_SIG = """003d14370ad939a428a7069c7ee8ab316a28c5dc1ec5401d5872b6b2f63c18dd7d474fa2690277b678b2e1f338b2265d0c03934cfb98c960fc2f49930127bc0e"""

internal const val BAD_FILE_DOTDOT_JSON = """{"version":"0.1.1","versionCode":2,"file":"../x.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_FILE_DOTDOT_SIG = """1dcf85d0ae2c407f9419a6dc3858e11937c2b3ee9da45e243619bfdeef24b8b5c4ba8d9d3484eaec8c2571ef7edc5c6cca812ff08036679ce08d702405f1800b"""

internal const val BAD_FILE_SLASH_JSON = """{"version":"0.1.1","versionCode":2,"file":"a/xMusic-1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_FILE_SLASH_SIG = """01bfeb72bdf4403813156af2070dbdfa048ee6da9043465a64d666c347e733e72701f4fd5d2a9a47a10c56c59a9ee0e988f73cb39f4fdfbae2080ccc54b2680d"""

internal const val BAD_FILE_BACKSLASH_JSON = """{"version":"0.1.1","versionCode":2,"file":"a\\xMusic-1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_FILE_BACKSLASH_SIG = """891b7ff04b1f9bf2290ada027b3c06deb0b097651764ee83775044716e17b39337453c9a5e6bfb465cd69dc2cfa0d0527d8c597f0c150c8a03c4882b17115e08"""

internal const val BAD_FILE_EXT_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-1.zip","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_FILE_EXT_SIG = """963dedbdbc2eba32a74dbe24df7dbb809eecf92438a4cc6a19fec00888eebc679620836cbb48a5918dd314d09bab555f7e3c1c673f264864662dd3978cd39807"""

internal const val BAD_SIZE_ZERO_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-0.1.1.apk","size":0,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_SIZE_ZERO_SIG = """622a3433941f49db36c9279911ff7e3f33465dfe9790ffb8ef4c20f1662700771e6b0ed3a86181812c225333f14b3231404a2cf75e73ae6073f63e6795e01105"""

internal const val BAD_SIZE_BIG_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-0.1.1.apk","size":314572801,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_SIZE_BIG_SIG = """572ea3c669b3f9e3d8eeee642b9403c0451364f2288f171c9ec6cc6f3b3f08ff2771a558c9f3cb149dbb02cf87556bf028ce3ea216e794549bf65ce18931f004"""

internal const val BAD_SHA_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-0.1.1.apk","size":1234,"sha256":"zze279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_SHA_SIG = """40697f4ef9186d23e8c2e6a5c2c76cfb338ba0dec8da616697952a8454e6a0db99256e7632ef0ffacfbd22f844556d59184e8d0f710d0f70b871b8915a02030c"""

internal const val BAD_VERSION_EMPTY_JSON = """{"version":"","versionCode":2,"file":"xMusic-0.1.1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":26}"""

internal const val BAD_VERSION_EMPTY_SIG = """cc6b7a679ca189bec12d2131905a7e822091eb329f356b9ec511c151f0e1629c284711fc427e53ea12b721c22eab33e3f3a2e344c87ebc5b5c5938ece439cd02"""

internal const val BAD_NOTES_LONG_JSON = """{"version":"0.1.1","versionCode":2,"file":"xMusic-0.1.1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn","minSdk":26}"""

internal const val BAD_NOTES_LONG_SIG = """54606f06ca91b4ddf50b75247ed2a28cdcf72390a0ce5cc5164f5bc0aafb57264a25149808aa9440367e665305779cb3f62fe1866fba6cb5c818a75c5d5b0e0b"""

internal const val BETA_JSON = """{"version":"0.2.0-beta","versionCode":7,"file":"xMusic-0.2.0-beta_1.apk","size":1234,"sha256":"0be279b0410c665f298717233b46e9d013c0d2a2f5a261a2ec1effe62b7e2627","notes":"Test build from the project feed.","minSdk":34}"""

internal const val BETA_SIG = """d1429d3af08dd51b2f5248371950e51020bff6cee519115d5c1a7665b77dc29c447bbecd1caeab7dc7f9cd2608d5e562b692c055ff65651b9ca3938a43d79e03"""

internal const val SIG_S_GE_L = """c19d42c43205a279c7a01fb1eced30e8f7f82066a9ef6a1cf5c11d575013c81cedd3f55c1a631258d69cf7a2def9de1400000000000000000000000000000010"""

internal const val PK_NONCANON = """edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"""

internal const val SIG_TRUNC = """c19d42c43205a279c7a01fb1eced30e8f7f82066a9ef6a1cf5c11d575013c81c8f91773386ccc3b98be6ea7fc7b9a4de742dad321e3256240eac48b5"""

internal const val SIG_NONHEX = """zz9d42c43205a279c7a01fb1eced30e8f7f82066a9ef6a1cf5c11d575013c81c8f91773386ccc3b98be6ea7fc7b9a4de742dad321e3256240eac48b54893f405"""

internal const val PK_SHORT = """08875043401444ba4968799ac6fdc2320b2f4ff853c51bd46ae6f1d66fce21"""
