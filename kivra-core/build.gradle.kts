// kivra-core: domain types, state machines and Port interfaces (design #1 section 4).
// Pure Kotlin: no Ktor / Exposed / JDBC dependency. Adapters live in later milestones.
// kotlinx-serialization-json は CREATE_CHILD の子定義 payload の解析のみに使う
// (parser だけで、シリアライザのコンパイラプラグインは使わない)。
dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
}
