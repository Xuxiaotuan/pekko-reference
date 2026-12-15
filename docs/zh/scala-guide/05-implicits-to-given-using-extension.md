# Scala 深度精讲（五）：上下文抽象大重构——告别 `implicit` 魔法，拥抱 `given / using / extension / derives`

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

如果只用一句话概括 **Scala 2 到 Scala 3 最具历史意义的革新**，那就是：**把一个被过度滥用的 `implicit` 关键字，按意图彻底拆解成了 `given`、`using`、`extension` 和 `Conversion` 四个正交清晰的概念！**

在 Scala 2 中，很多新手被 `implicit` 劝退，根本不是因为概念本身难，而是因为 **4 件风马牛不相及的事全叫 `implicit`**。这一篇带你彻底吃透 **Type Class（类型类）** 模式，并用并排代码把 Scala 2 与 Scala 3 的上下文抽象一次对齐。

---

## 1 为什么 Scala 2 的 `implicit` 让人头大？一词四用全景对照

在 Scala 2 里，你看到的 `implicit` 可能同时扮演四种完全不同的角色；Scala 3 把它们**按语义意图一对一拆开**：

```mermaid
flowchart LR
    IMP["Scala 2: 万能关键字 implicit<br/>(一词四用，极易误解与误触发)"]
    IMP -->|"1. 给已有类型加方法"| G1["Scala 3: extension (x: T) def ...<br/>(零装箱扩展方法)"]
    IMP -->|"2. 提供类型类/上下文实例"| G2["Scala 3: given ... with ...<br/>(显式声明上下文提供者)"]
    IMP -->|"3. 接收上下文依赖参数"| G3["Scala 3: (using ctx: C)<br/>(区分普通入参与上下文入参)"]
    IMP -->|"4. 隐式类型自动转换"| G4["Scala 3: given Conversion[A, B]<br/>(严格受限, 防止静默魔术转换)"]
```

| 使用意图 | Scala 2.13 写法 | Scala 3 现代写法 | Scala 3 解决的核心痛点 |
| --- | --- | --- | --- |
| **扩展方法** | `implicit class RichStr(val s: String) extends AnyVal { def ... }` | **`extension (s: String) def ...`** | 彻底消除包装类样板与 `AnyVal` 装箱漏洞 |
| **提供上下文实例** | `implicit val ec` / `implicit object IntOrd` / `implicit def listOrd[A](implicit ...)` | **`given ...`**（支持匿名 `given` 与带条件 `given [A: Ord]: Ord[List[A]]`） | 不再需要绞尽脑汁给隐式对象起无意义名字 |
| **消费上下文参数** | `def run(x: Int)(implicit ec: ExecutionContext)` | **`def run(x: Int)(using ec: ExecutionContext)`** | 调用时若显式传参必须写 `(using customEc)`，绝不和普通重载混淆 |
| **召唤当前上下文** | `implicitly[JsonEncoder[A]]` | **`summon[JsonEncoder[A]]`** | 语义更直观且精确保留单例/细化类型 |
| **导入上下文实例** | `import MyCodecs._`（普通符号与隐式混在一起全导！） | **`import MyCodecs.given`**（普通符号与 `given` **严格分离导入**！） | 极大减少命名冲突与意外隐式污染 |

---

## 2 终极对比：用 Type Class（类型类）写一个 JSON 编码器

**Type Class（类型类）** 是 Scala 区别于传统 Java 继承体系的最大架构杀器：**无需修改 `Int`、`String` 或第三方库类的源码（不需要 `extends JsonWritable`），就能在外部按需为其赋予全新的多态行为（特设多态 Ad-hoc Polymorphism）**！

下面用完全相同的 `JsonEncoder[A]` 分别写出 **Scala 2.13** 与 **Scala 3** 完整实现，感受差距：

### Scala 2.13 写法
```scala
// 1. 定义类型类契约
trait JsonEncoder[A] {
  def encode(value: A): String
}

// 2. 提供默认实例（放入伴生对象，无需额外 import 即可自动找到）
object JsonEncoder {
  def apply[A](implicit enc: JsonEncoder[A]): JsonEncoder[A] = enc

  implicit val intEncoder: JsonEncoder[Int] = (v: Int) => v.toString
  implicit val strEncoder: JsonEncoder[String] = (v: String) => s""""$v""""

  // 递归派生：只要元素 A 有编码器，List[A] 自动获得编码器！
  implicit def listEncoder[A](implicit elemEnc: JsonEncoder[A]): JsonEncoder[List[A]] =
    (xs: List[A]) => xs.map(elemEnc.encode).mkString("[", ",", "]")

  // 3. 扩展方法语法糖（需套一层 implicit class）
  implicit class JsonOps[A](private val value: A) extends AnyVal {
    def toJson(implicit enc: JsonEncoder[A]): String = enc.encode(value)
  }
}

// 使用：
import JsonEncoder._
val s: String = List(1, 2, 3).toJson // "[1,2,3]"
```

### Scala 3 写法（清爽到极致！）
```scala
// 1. 定义类型类契约 + 原生 extension 方法直接写在 trait 内！
trait JsonEncoder[A]:
  extension (value: A) def toJson: String

// 2. 提供 given 实例（可匿名，自动递归组合）
object JsonEncoder:
  given JsonEncoder[Int] with
    extension (v: Int) def toJson: String = v.toString

  given JsonEncoder[String] with
    extension (v: String) def toJson: String = s""""$v""""

  given [A](using elemEnc: JsonEncoder[A]): JsonEncoder[List[A]] with
    extension (xs: List[A]) def toJson: String =
      xs.map(_.toJson).mkString("[", ",", "]")

// 使用（甚至无需手动 import JsonOps，伴生对象里的 given 自动在解析作用域内！）：
val s: String = List(1, 2, 3).toJson // "[1,2,3]"
```

---

## 3 Scala 3 杀手锏：`derives` 零样板类型类自动派生

在 Scala 2 里，如果项目有 50 个业务 `case class`，要想给每个类自动生成 JSON Codec、Equality 或 Show 实例，往往需要依赖复杂的 `shapeless` 编译期黑魔法，把编译速度拖慢几倍。

Scala 3 原生内置了 **`Mirror` + `derives`** 机制：

```scala
// Scala 3：一行 `derives` 编译期自动生成完整 Codec / Eq / Ordering，零运行时反射！
final case class TaskView(taskId: String, phase: String, lagMs: Long)
    derives CanEqual, JsonEncoder
```

并且 Scala 3 还引入了 **严格相等性检查（Multiversal Equality，`CanEqual`）**：
- 在 Scala 2（以及 Java）里，`1 == "hello"` 居然能编译通过（只是默默返回 `false`）！
- 在 Scala 3 开启 `import scala.language.strictEquality` 后，不同类型直接 `==` 会**直接编译报错**，彻底根治隐蔽的类型比对 Bug！

---

## 4 上下文解析作用域（Implicit / Given Resolution）的铁律

不管 Scala 2 还是 Scala 3，编译器找一个 `using / implicit` 实例时只看**两个地方**，记住这两层就绝不会迷路：
1. **当前词法作用域（Lexical Scope）**：本地 `val/given`、外层类成员、显式 `import` 进来的实例（Scala 3 必须用 `import Foo.given` 显式导入）；
2. **关联类型的伴生对象（Implicit / Given Scope）**：目标类型 `A`、类型类 `JsonEncoder` 以及其所有父类型/类型参数的伴生对象。

> **架构最佳实践**：**永远把默认的类型类实例放进类型类或领域模型的伴生对象里**，让调用方**零 `import`** 直接可用；仅在需要覆盖特定策略（比如特殊时间格式 Codec）时，才在局部作用域显式 `import CustomCodecs.given`！

---

## 小结

从 Scala 2 的 `implicit` 到 Scala 3 的 `given / using / extension / derives / import .given`，**底层的 Type Class 设计思想一脉相承，但代码可读性与工程安全性提升了整整一个时代**。

最后一篇，我们把视角拉回真实生产落地：**`Future` 异步并发陷阱、Scala 2 到 Scala 3 元编程宏（Macro）大换血，以及企业级 Scala 2.13 ↔ Scala 3 混合互操作与平滑迁移实战指南**——见[第六篇：并发、元编程宏与生产工程迁移](06-concurrency-macros-and-migration-guide.md)。
