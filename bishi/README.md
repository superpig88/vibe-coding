# 电路图元器件名称解析系统

这是一个 Java 前后端可视化项目：打开网页上传电路图 PDF，后端调用本机 PDF 渲染工具和 Windows 中文 OCR，输出元器件名称文本清单，并提供测试中心、分类可视化和操作手册。

## 编译

```powershell
cd E:\stuJava\bishi
mkdir build
javac -encoding UTF-8 -d build CircuitPdfOcr.java CircuitPdfOcrWeb.java
```

## 启动

```powershell
java -cp build CircuitPdfOcrWeb
```

浏览器打开：

```text
http://127.0.0.1:8080/
```

## 页面模块

- 解析工作台：上传 PDF，先读取页数，再选择全部页面或指定页码执行 OCR 解析，展示元器件清单和分类统计。
- 测试中心：运行环境检查、样例页识别、长页切块、全量解析测试。
- 操作手册：查看系统功能、操作流程、测试说明和维护方式。

独立文档：

- `技术文档.md`
- `操作手册.md`

## 命令行方式

```powershell
java -cp build CircuitPdfOcr
```

默认结果输出到：

```text
E:\stuJava\bishi\output\components.txt
```

指定页码解析：

```powershell
java -cp build CircuitPdfOcr --pages 2,5,10-12
```
