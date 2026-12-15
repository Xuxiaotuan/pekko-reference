# Scala 深度精讲（一）：语言哲学与语法演进——从 Scala 2.13 到 Scala 3 的底层变革

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

**Scala（Scalable Language，可扩展语言）**由洛桑联邦理工学院（EPFL）的 Martin Odersky 教授于 2004 年推出。从 Apache Spark、Apache Kafka 到 Apache Pekko，JVM 大数据与分布式系统的半壁江山都用 Scala 写就。而 **Scala 3（代号 Dotty）** 则是这门语言历时十年的彻底重写——它不是一次小版本补丁，而是把语言建立在了全新的数学基础之上。

第一篇先讲透 Scala 的三大核心设计哲学，再带你逐项对照 **Scala 2.13 与 Scala 3** 在语法、入口、顶层组织与编译器底层（**DOT + TASTy**）上的关键差异。

---

## 1 Scala 的三大核心语言哲学

### 1.1 面向对象（OOP）与函数式（FP）的彻底融合
在 Java 里，基本类型 `int` 不是对象，方法也不是值；在纯函数式语言（如 Haskell）里，模块化封装有时又显得过于抽象。Scala 做了极致的统一：
- **万物皆对象**：数字 `1`、函数 `x => x + 1`、甚至运算符 `+` 都是对象的方法（`1 + 2` 等价于 `1.+(2)`）；
- **万物皆表达式（Expression-Oriented）**：`if / else`、`match`、`try / catch` 全部有返回值，几乎不需要临时 `var` 变量！

```scala
// 告别命令式临时变量：if / match 直接求值绑定不可变 val
val status: String =
  if (retries == 0) "HEALTHY"
  else if (retries < 5) "DEGRADED"
  else "FAILED"
```

### 1.2 默认不可变（Immutability First）
Scala 在语法与标准库设计上极力引导开发者使用 **`val`（不可变引用）** 和 **不可变集合（`scala.collection.immutable.*` 默认自动导入）**。在多线程与 Apache Pekko Actor 并发世界里，不可变对象天然线程安全，不需要防御性拷贝，也不需要加锁。

### 1.3 可扩展（Scalable）的统一内核
无论是写 20 行运维脚本，还是写像 `pekko-reference` 这样 4.4 万行的多模块分布式存储引擎，Scala 都能用同一套核心抽象（`trait`、类型类、模式匹配、高阶函数）平滑支撑，而不必像 Java 那样依赖海量外部注解处理器与字节码魔法。

---

## 2 Scala 2.13 vs Scala 3 顶层语法与结构差异全景

Scala 3 最大的体感变化是：**大幅削减样板代码（Boilerplate）与冗余括号，让语法更像 Python 一样清爽，同时保持比 Java 强得多的静态类型安全**。

### 2.1 大括号语法 vs 可选缩进语法（Optional Braces）
Scala 3 **同时完全支持** 传统大括号 `{ ... }` 与全新显著缩进语法（Significant Indentation，搭配 `:`、`then`、`do`、`end`）：

```scala
// ===== Scala 2.13（必须用大括号与条件小括号）=====
def classify(lagMs: Long): String = {
  if (lagMs < 100) {
    "FAST"
  } else {
    "SLOW"
  }
}

for (i <- 1 to 3) {
  println(i)
}
```

```scala
// ===== Scala 3（清爽缩进 + then / do / 可选 end 标记）=====
def classify(lagMs: Long): String =
  if lagMs < 100 then
    "FAST"
  else
    "SLOW"

for i <- 1 to 3 do
  println(i)
end for // 长代码块末尾可用 end 清晰标明闭合，替代难数清的 `}}}`
```

### 2.2 告别 `package object`：顶层定义（Top-Level Definitions）
在 Scala 2 中，所有 `val`、`def`、`type` 都必须塞在某个 `object` 或 `package object` 里；Scala 3 允许**直接在 `.scala` 文件顶层写函数、常量与类型别名**：

```scala
// ===== Scala 2.13 =====
package cn.xuyinyin.math

package object ops {
  val Pi: Double = 3.1415926
  def square(x: Double): Double = x * x
}
```

```scala
// ===== Scala 3（无需 package object 包装）=====
package cn.xuyinyin.math

val Pi: Double = 3.1415926
def square(x: Double): Double = x * x
```

### 2.3 程序入口：`extends App` vs `@main` 注解
Scala 2 的 `extends App` 依赖 `DelayedInit` 编译器魔法（在多线程初始化时暗藏竞态坑），Scala 3 彻底废弃了 `DelayedInit`，推出类型安全的 **`@main`**（自动帮你解析命令行参数类型！）：

```scala
// ===== Scala 2.13 =====
object ServerMain extends App {
  val port = if (args.nonEmpty) args(0).toInt else 8080
  println(s"Starting on $port")
}
```

```scala
// ===== Scala 3（自动解析 String -> Int 命令行参数，带友好报错）=====
@main def startServer(port: Int = 8080): Unit =
  println(s"Starting on $port")
```

### 2.4 `new` 关键字省略（Universal Apply Methods）
在 Scala 2 里，普通类必须写 `new StringBuilder()`，只有 `case class` 可以省掉 `new`；Scala 3 为所有普通类自动生成构造代理，直接写 `StringBuilder()` 即可！

---

## 3 看不见的革命：DOT 演算与 TASTy 中间格式

语法变清爽只是表象，Scala 3 真正让语言研究者和架构师振奋的，是底层两项彻底重构：

```mermaid
flowchart LR
    SRC["Scala 3 源码 (.scala)"] --> DOTC["Dotty 编译器<br/>(基于 DOT 依赖对象类型演算)"]
    DOTC --> CLS[".class JVM 字节码<br/>(供 JVM 直接运行)"]
    DOTC --> TASTY[".tasty 完整类型抽象语法树<br/>(跨大版本兼容 + 宏 + IDE + 增量编译)"]
    TASTY -->|"Scala 3.x 读取"| S3["未来 Scala 3.5 / 3.7 无缝兼容"]
    TASTY -->|"与 Scala 2.13 双向互操作"| S2["Scala 2.13 库可直接被 Scala 3 调用!"]
```

1. **从经验规则到形式化数学根基（DOT 演算）**：Scala 2 的类型系统经过十几年增量修补，存在极少数边缘不健全（Unsoundness）与推理角落；Scala 3 以经过 Coq 机械化证明健全性的 **DOT（Dependent Object Types）演算** 为核心重新设计，类型推导更稳、报错信息直接高亮精确位置并给出修复建议。
2. **TASTy（Typed Abstract Syntax Trees）终结二进制碎片化**：
   - 在 Scala 2 时代，`2.11`、`2.12`、`2.13` 之间二进制互不兼容，每次大版本升级整个生态都要重新交叉编译一遍；
   - Scala 3 编译产出 `.class` 的同时，将完整的类型化抽象语法树打包进 **`.tasty`** 文件——实现**长周期向后二进制兼容**（3.0 编译的库在 3.3 / 3.6 上直接跑），还直接支持 **Scala 3 读取 Scala 2.13 的 `.jar` 依赖**！

---

## 小结

| 维度 | Scala 2.13 | Scala 3（3.x） |
| --- | --- | --- |
| **代码块语法** | 必须使用 `{ ... }` 与 `if (...)` | 大括号与缩进语法并存，`then / do / end` |
| **顶层成员** | 需放进 `object` 或 `package object` | 直接在文件顶层定义 `def / val / type` |
| **程序入口** | `def main(args: Array[String])` / `extends App` | `@main def run(port: Int)`（强类型参数解析） |
| **编译器底座** | `scalac`（无独立 TASTy） | **Dotty (DOT 演算) + TASTy**（长周期二进制兼容） |

立稳了语言哲学与语法总览，下一篇我们进入 Scala 最日常也最迷人的武器——**代数数据类型（ADT）、模式匹配与零开销类型封装**，看 Scala 3 如何用 `enum`、`A | B` 和 `opaque type` 全面升级数据建模——见[第二篇：代数数据类型与模式匹配](02-adt-pattern-matching-and-error-handling.md)。
