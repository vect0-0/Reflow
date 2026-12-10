// macOS, no packages: swift tools/make-pdf-stage-fixture.swift NEW_DIRECTORY
// Both photos and all PDF content are synthetic. Geometry is in unrotated PDF points (bottom-left origin).
import AppKit
import CoreText
import PDFKit

func fail(_ s: String) -> Never { FileHandle.standardError.write(Data((s + "\n").utf8)); exit(2) }
guard CommandLine.arguments.count == 2 else { fail("Usage: swift tools/make-pdf-stage-fixture.swift NEW_DIRECTORY") }
let dir = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
guard !FileManager.default.fileExists(atPath: dir.path) else { fail("Use a fresh output directory") }
try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
let paper = CGRect(x: 0, y: 0, width: 432, height: 576)
var media = paper
let data = NSMutableData()
let pdf = CGContext(consumer: CGDataConsumer(data: data)!, mediaBox: &media, nil)!
let nameRect = CGRect(x: 110, y: 395, width: 230, height: 34)
let checkRect = CGRect(x: 110, y: 355, width: 22, height: 22)
let signature = CGRect(x: 110, y: 74, width: 184, height: 60)
let photo = CGRect(x: 100, y: 178, width: 200, height: 152)
func line(_ text: String, _ x: CGFloat, _ y: CGFloat, _ size: CGFloat = 14, on ctx: CGContext = pdf) {
    let font = NSFont(name: "PingFangSC-Regular", size: size)!
    let s = NSAttributedString(string: text, attributes: [.font: font, .foregroundColor: NSColor.black])
    let ct = CTLineCreateWithAttributedString(s)
    ctx.textMatrix = .identity; ctx.textPosition = CGPoint(x: x, y: y)
    if ctx === pdf {
        // Older Android PDFium misrenders Quartz subset font glyph IDs. Keep the exact selectable
        // text as an invisible layer and draw the original glyph outlines at the same positions.
        ctx.saveGState(); ctx.setTextDrawingMode(.invisible); CTLineDraw(ct, ctx); ctx.restoreGState()
        ctx.saveGState(); ctx.setFillColor(gray: 0, alpha: 1)
        for run in CTLineGetGlyphRuns(ct) as! [CTRun] {
            let n = CTRunGetGlyphCount(run); var glyphs = [CGGlyph](repeating: 0, count: n)
            var positions = [CGPoint](repeating: .zero, count: n); let range = CFRange(location:0,length:0)
            CTRunGetGlyphs(run,range,&glyphs); CTRunGetPositions(run,range,&positions)
            let f = (CTRunGetAttributes(run) as NSDictionary)[kCTFontAttributeName] as! CTFont
            for i in 0..<n { var t = CGAffineTransform(translationX: x+positions[i].x, y:y+positions[i].y)
                if let path = CTFontCreatePathForGlyph(f,glyphs[i],&t) { ctx.addPath(path) }
            }
        }; ctx.fillPath(); ctx.restoreGState()
    } else { CTLineDraw(ct,ctx) }
}
func box(_ r: CGRect) {
    pdf.setStrokeColor(CGColor(gray: 0.32, alpha: 1)); pdf.setLineWidth(1); pdf.stroke(r)
}
pdf.beginPDFPage(nil)
line("报名登记表", 36, 517, 26); line("SYNTHETIC  /  FORM-A", 36, 487)
line("姓名", 36, 406); box(nameRect)
line("参加", 36, 359); box(checkRect); line("线下活动", 143, 359)
line("付款期限 30 天", 36, 294, 17)
line("场地费", 36, 246); line("275 元", 160, 246)
line("材料费", 36, 202); line("275 元", 160, 202)
line("手写签名", 36, 98); box(signature)
line("原页 A", 36, 36, 11)
pdf.endPDFPage()
pdf.beginPDFPage(nil)
// Typeset the second page in the *displayed* landscape orientation. The stored
// page stays portrait, is cropped asymmetrically, and is rotated 90 degrees.
pdf.saveGState(); pdf.translateBy(x: 432, y: 0); pdf.rotate(by: .pi / 2)
line("凭证附件", 42, 340, 24); line("SYNTHETIC  /  PHOTO-B", 42, 312)
line("请在框内放置照片或印章", 42, 278); pdf.restoreGState()
box(photo)
pdf.endPDFPage(); pdf.closePDF()
let doc = PDFDocument(data: data as Data)!
let a = doc.page(at: 0)!, b = doc.page(at: 1)!
b.rotation = 90; b.setBounds(CGRect(x: 12, y: 18, width: 404, height: 534), for: .cropBox)
let field = PDFAnnotation(bounds: nameRect, forType: .widget, withProperties: nil)
field.widgetFieldType = .text; field.fieldName = "registration.name"; field.font = NSFont.systemFont(ofSize: 16)
field.widgetStringValue = ""; field.shouldPrint = true; a.addAnnotation(field)
let checkbox = PDFAnnotation(bounds: checkRect, forType: .widget, withProperties: nil)
checkbox.widgetFieldType = .button; checkbox.widgetControlType = .checkBoxControl; checkbox.fieldName = "registration.attend"
checkbox.buttonWidgetStateString = "Yes"; checkbox.buttonWidgetState = .offState; checkbox.shouldPrint = true
a.addAnnotation(checkbox)
let note = PDFAnnotation(bounds: CGRect(x: 360, y: 407, width: 20, height: 20), forType: .text, withProperties: nil)
note.contents = "导入样本便签"; note.userName = "Fixture"; a.addAnnotation(note)
let band = CGRect(x: 34, y: 484, width: 158, height: 17)
let highlight = PDFAnnotation(bounds: band, forType: .highlight, withProperties: nil)
highlight.quadrilateralPoints = [NSPoint(x: 0, y: band.height), NSPoint(x: band.width, y: band.height), NSPoint.zero, NSPoint(x: band.width, y: 0)].map { NSValue(point: $0) }
highlight.userName = "Fixture"; highlight.color = .yellow; highlight.contents = "导入样本高亮"; a.addAnnotation(highlight)
let trace = PDFAnnotation(bounds: CGRect(x: 64, y: 80, width: 22, height: 38), forType: .ink, withProperties: nil)
let path = NSBezierPath(); path.move(to: NSPoint(x: 1, y: 1)); path.line(to: NSPoint(x: 10, y: 35)); path.line(to: NSPoint(x: 20, y: 10))
trace.add(path); trace.userName = "Fixture"; trace.color = .blue; trace.contents = "导入样本笔迹"; b.addAnnotation(trace)
let pdfURL = dir.appendingPathComponent("stage-registration.pdf")
guard doc.write(to: pdfURL) else { fail("Cannot serialize PDF") }
let helper = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("pdf-stage-form.py")
let register = Process(); register.executableURL = URL(fileURLWithPath: "/usr/bin/python3")
register.arguments = ["-I", helper.path, pdfURL.path]; try register.run(); register.waitUntilExit()
guard register.terminationStatus == 0 else { fail("Cannot register AcroForm widgets") }

// The asymmetric corner pattern and big upright triangle distinguish both page order and photo orientation.
func image(_ name: String, _ width: Int, _ height: Int, _ type: NSBitmapImageRep.FileType) throws {
    let rgb = CGColorSpace(name: CGColorSpace.sRGB)!
    let bitmap = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                           space: rgb, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    let w = CGFloat(width), h = CGFloat(height)
    func fill(_ r: CGFloat, _ g: CGFloat, _ b: CGFloat, _ rect: CGRect) {
        bitmap.setFillColor(red: r, green: g, blue: b, alpha: 1); bitmap.fill(rect)
    }
    fill(0.94, 0.77, 0.19, CGRect(x: 0, y: 0, width: w, height: h))
    fill(0.02, 0.61, 0.65, CGRect(x: 0, y: h*0.72, width: w, height: h*0.28))
    fill(0.78, 0.14, 0.33, CGRect(x: 0, y: 0, width: w*0.28, height: h*0.24))
    bitmap.setFillColor(gray: 0.07, alpha: 1); bitmap.move(to: .init(x: w*0.5,y: h*0.8))
    bitmap.addLine(to: .init(x: w*0.32,y: h*0.47)); bitmap.addLine(to: .init(x: w*0.68,y: h*0.47)); bitmap.fillPath()
    line(name.contains("portrait") ? "P / 01" : "L / 02", w*0.31, h*0.24, h*0.1, on: bitmap)
    let encoded = NSBitmapImageRep(cgImage: bitmap.makeImage()!).representation(using: type, properties: [.compressionFactor: 0.92])!
    try encoded.write(to: dir.appendingPathComponent(name))
}
try image("stage-proof-portrait.jpg", 240, 360, .jpeg)
try image("stage-proof-landscape.png", 360, 240, .png)
print(pdfURL.path)
