# Scala 深度精讲（二）：代数数据类型（ADT）与模式匹配——从 `sealed trait` 到 Scala 3 `enum`、Union 与 Opaque Type

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

写好 Scala 的第一秘诀是：**“让非法状态在类型系统中根本无法被构造出来（Make Illegal States Unrepresentable）”**。

达成这个目标的核心武器就是 **代数数据类型（ADT, Algebraic Data Types）** 与 **编译器穷尽检查的模式匹配（Exhaustive Pattern Matching）**。这一篇深度剖析 ADT 建模方法，并重点对照 **Scala 3 带来的四大革命性新类型：`enum`、Union Type (`A | B`)、Intersection Type (`A & B`) 与零装箱 `opaque type`**。

---

## 1 什么是代数数据类型（ADT）？积类型与和类型

不要被“代数”二字吓到，它只包含两种组合方式：
- **积类型（Product Type，“且 / AND”）**：用 `case class` 表示，一个值同时包含多个字段（可能取值数 = 各字段取值数之**积**）。例如 `User(id: Long, active: Boolean)`；
- **和类型（Sum Type，“或 / OR”）**：表示一个值只能是有限几个分支中的**某一个**（可能取值数 = 各分支取值数之**和**）。例如一个支付结果只能是“成功”或“余额不足”或“超时”。

### Scala 2.13 vs Scala 3 定义和类型（ADT）对比

```scala
// ===== Scala 2.13：sealed trait + final case class/object =====
sealed trait PaymentResult
object PaymentResult {
  final case class Succeeded(txId: String, paidAt: Long) extends PaymentResult
  final case class InsufficientFunds(shortfall: Long)    extends PaymentResult
  case object GatewayTimeout                             extends PaymentResult
}
```

```scala
// ===== Scala 3：一等公民 enum（同时支持简单枚举、带参 ADT 与 GADT！）=====
enum PaymentResult:
  case Succeeded(txId: String, paidAt: Long)
  case InsufficientFunds(shortfall: Long)
  case GatewayTimeout
```

**为什么 Scala 3 的 `enum` 彻底碾压了 Scala 2 的 `Enumeration` 和 `sealed trait` 样板？**
1. Scala 2 老式 `object Color extends Enumeration` 存在**类型擦除缺陷**（无法做穷尽匹配，且两个枚举的 `Value` 擦除后撞签名），生产上几乎被全面拉黑；
2. Scala 3 的 `enum` 底层由编译器自动生成干净的 `sealed abstract class + final case class`，同时自带 `.values`、`.ordinal`、`.valueOf("...")`，既能当 Java 枚举用（加 `extends java.lang.Enum[...]` 还能直接互操作），又能无缝建模复杂参数化 ADT！

---

## 2 模式匹配与编译期穷尽性检查

搭配 `sealed trait`（Scala 2）或 `enum`（Scala 3），编译器会在你漏写分支时直接发出警告（配合 `-Xfatal-warnings` 直接编译报错）：

```scala
def formatResult(res: PaymentResult): String = res match
  case PaymentResult.Succeeded(txId, _) => s"OK: $txId"
  case PaymentResult.InsufficientFunds(n) if n > 1000 => s"Large shortfall: $n" // Guard 守卫条件
  case PaymentResult.InsufficientFunds(n) => s"Shortfall: $n"
  case PaymentResult.GatewayTimeout       => "RETRY_LATER"
```

除了常规分支解构，Scala 的模式匹配还支持：
- **嵌套解构与别名绑定（`@`）**：`case order @ Order(_, items @ head :: tail)` 同时拿到整体对象与拆开的子元素；
- **自定义提取器（`unapply`）**：让任意非 `case class` 对象（比如正则表达式 `val DatePat = "(\\d{4})-(\\d{2})".r`）也能直接写 `case DatePat(year, month) => ...`！

---

## 3 Scala 3 三大革命性新类型（vs Scala 2 痛点）

### 3.1 并集类型 Union Types（`A | B`）——不再强迫每处都造新 `sealed trait`
在 Scala 2 中，如果一个函数可能返回 `User` 或 `ErrorCode`，你必须包装一层 `Either[ErrorCode, User]`（运行期多分配一层 `Left/Right` 堆对象），或临时新建一个 `sealed trait`。

Scala 3 直接内置了**无需包装、交换律成立的 Union Type (`A | B`)**：
```scala
// Scala 3：零包装对象！A | B 与 B | A 等价
def findUser(id: Long): User | NotFound | DbError =
  if id <= 0 then NotFound(id)
  else User(id, "alice")

val res = findUser(42)
res match
  case u: User     => println(u.name)
  case nf: NotFound => println(s"missing ${nf.id}")
  case err: DbError => println(err.msg)
```
> **注意**：`Either[L, R]` 依然有不可替代的价值（它是右偏 Monad，可以直接放进 `for` 推导链式短路）；而 `A | B` 更适合扁平、无装箱开销的多态入参与局部返回类型！

### 3.2 交集类型 Intersection Types（`A & B`）——取代 Scala 2 的 `A with B`
Scala 2 使用 `A with B` 表示同时满足两个特质，但在线性化顺序下 `A with B` 与 `B with A` 并不完全对称；Scala 3 用 **`A & B`**（严格满足交换律的数学交集）取而代之（例如 `def save(x: Loggable & Serializable): Unit`）。

### 3.3 不透明类型别名 Opaque Type Aliases——零装箱开销的新类型（完胜 `AnyVal`！）
业务里常把 `userId: Long` 和 `orderId: Long` 传反引发线上事故。怎么在**编译期严格区分它们、同时运行期零对象分配**？

- **Scala 2 的妥协方案（`extends AnyVal` 值类）**：
  ```scala
  // Scala 2.13：放进 List[UserId]、Option[UserId] 或泛型方法时仍会悄悄退化装箱分配堆对象！
  final class UserId(val value: Long) extends AnyVal
  ```
- **Scala 3 的终极方案（`opaque type`）**：
  ```scala
  // Scala 3：编译期 100% 独立类型，运行期字节码里彻底擦除为原生 primitive `long`，永远 0 装箱！
  object DomainIds:
    opaque type UserId  = Long
    opaque type OrderId = Long

    object UserId:
      def apply(raw: Long): UserId = raw
    extension (id: UserId)
      def rawValue: Long = id

  import DomainIds.*
  val u: UserId = UserId(1001L)
  // val bad: OrderId = u  <-- 编译直接报错！但运行期 JVM 字节码里 u 就是个原生 long!
  ```

---

## 4 用类型消灭 `null` 与裸异常：`Option` / `Either` / `Try`

Scala 工程极力避免裸 `null` 和用 `throw Exception` 控制业务流，而是把“可能缺失”和“可能失败”显式编码进返回类型：

| 容器类型 | 表达语义 | 适用场景 |
| --- | --- | --- |
| **`Option[A]`** (`Some(a)` / `None`) | 值可能不存在 | 缓存查询、Map 取键、可选配置项（彻底告别 `NullPointerException`） |
| **`Either[E, A]`** (`Left(e)` / `Right(a)`) | 业务预期内的明确错误 `E` 或正常值 `A` | 校验失败、余额不足、协议解码失败（Scala 2.12+ 默认右偏，支持 `for` 短路） |
| **`Try[A]`** (`Success(a)` / `Failure(th)`) | 捕获底层不可控 Java/IO 异常 | 包裹 JDBC、文件 I/O、第三方 Java SDK 的 `NonFatal` 异常 |

---

## 小结

| 建模需求 | Scala 2.13 最佳实践 | Scala 3 现代升级版 |
| --- | --- | --- |
| **有限状态 / 错误分支** | `sealed trait` + `final case class/object` | **`enum`**（自带 `.values` / `.ordinal` / GADT） |
| **零包装多类型联合** | `Either[A, B]` 或自定义 `sealed trait` | **Union Type `A \| B`** |
| **多能力组合约束** | `A with B` | **Intersection Type `A & B`** |
| **零开销强类型 ID** | `class Id(val v: Long) extends AnyVal`（有装箱漏洞） | **`opaque type Id = Long`**（彻底零装箱） |

数据建模立稳后，下一篇我们深入 Scala 的另一半灵魂——**高阶函数、尾递归字节码、Scala 2.13 现代集合架构与 `for` 推导脱糖真相**——见[第三篇：函数式编程与现代集合库](03-functional-programming-and-collections.md)。
