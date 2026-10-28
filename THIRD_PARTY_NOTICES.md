# 第三方代码说明

`VmValueIdentity.java` 的数值转换依据 VictoriaMetrics v1.154.1 的
[`lib/decimal/decimal.go`](https://github.com/VictoriaMetrics/VictoriaMetrics/blob/v1.154.1/lib/decimal/decimal.go)
改写为 Java，仅保留有限值的单点编码、解码和 Go 十次幂运算顺序。

VictoriaMetrics 由 VictoriaMetrics 团队及贡献者维护，采用 Apache License 2.0。
完整许可见 [VictoriaMetrics-Apache-2.0.txt](licenses/VictoriaMetrics-Apache-2.0.txt)。
