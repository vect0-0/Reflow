// macOS: swift tools/make-selection-fixture.swift /path/to/selection.pdf
// Synthetic text and graphics only. Final page intentionally has no text layer.
import AppKit
import CoreText
import PDFKit

guard CommandLine.arguments.count == 2 else { fatalError("Specify an output PDF") }
let data = NSMutableData()
var paper = CGRect(x: 0, y: 0, width: 420, height: 600)
let pdf = CGContext(consumer: CGDataConsumer(data: data)!, mediaBox: &paper, nil)!
func line(_ s: String, x: CGFloat, y: CGFloat, size: CGFloat) {
    let attrs: [NSAttributedString.Key: Any] = [.font: NSFont(name: "PingFangSC-Regular", size: size)!]
    pdf.textPosition = CGPoint(x: x, y: y)
    CTLineDraw(CTLineCreateWithAttributedString(NSAttributedString(string: s, attributes: attrs)), pdf)
}
for n in 1...3 {
    pdf.beginPDFPage(nil)
    if n < 3 {
        line("原页选区验收 · \(n)", x: 44, y: 506, size: 24)
        line("第一行：长按中文，拖动手柄。", x: 44, y: 452, size: 16)
        line("第二行：跨行高亮并保存批注。", x: 44, y: 426, size: 16)
        line("Reopen to verify the saved annotation.", x: 44, y: 380, size: 14)
    } else {
        pdf.setFillColor(CGColor(gray: 0.45, alpha: 1))
        pdf.fillEllipse(in: CGRect(x: 80, y: 300, width: 160, height: 160))
    }
    pdf.endPDFPage()
}
pdf.closePDF()
let doc = PDFDocument(data: data as Data)!
let rotated = doc.page(at: 1)!
rotated.setBounds(CGRect(x: 12, y: 18, width: 396, height: 558), for: .cropBox)
rotated.rotation = 90
let url = URL(fileURLWithPath: CommandLine.arguments[1])
guard doc.write(to: url), let reopened = PDFDocument(url: url), reopened.pageCount == 3,
      reopened.page(at: 0)?.string?.contains("第一行") == true, reopened.page(at: 1)?.rotation == 90,
      (reopened.page(at: 2)?.string ?? "").isEmpty else { fatalError("Fixture validation failed") }
