// macOS PDFKit / CoreGraphics, independent of Android PDFBox. Run `swift tools/verify-pdf-stage.swift` for usage.
import AppKit
import CryptoKit
import PDFKit

func stop(_ reason: String) -> Never { FileHandle.standardError.write(Data((reason + "\n").utf8)); exit(2) }
let args = Array(CommandLine.arguments.dropFirst())
let usage = """
Usage:
  swift tools/verify-pdf-stage.swift fixture SOURCE.pdf
  swift tools/verify-pdf-stage.swift inspect ANY.pdf
  swift tools/verify-pdf-stage.swift candidate SOURCE.pdf EDITED.pdf SHARED-ORIGINAL.pdf NEW-RENDER-DIRECTORY
Candidate case: move PHOTO-B to front without modifying fields,
comment ‘建议改为 15 天’ on ‘付款期限 30 天’ and ‘请核对这一项’ on the SECOND ‘275 元’. Preserve the three imported annotations.
Exit 0 for passing assertions, 1 for failed assertions, 2 for usage/unreadable input. Inspect only inventories; no acceptance verdict.
"""
guard let mode = args.first, (mode == "candidate" && args.count == 5) || (["fixture", "inspect"].contains(mode) && args.count == 2) else { stop(usage) }
func load(_ path: String) -> PDFDocument {
    guard let doc = PDFDocument(url: URL(fileURLWithPath: path)), !doc.isLocked, doc.pageCount > 0 else { stop("Unreadable or locked PDF: \(path)") }; return doc
}
func digest(_ path: String) throws -> String { SHA256.hash(data: try Data(contentsOf: URL(fileURLWithPath: path))).map { String(format: "%02x", $0) }.joined() }
func pages(_ doc: PDFDocument) -> [PDFPage] { (0..<doc.pageCount).compactMap { doc.page(at:$0) } }
func inventory(_ doc: PDFDocument) {
    for (i,p) in pages(doc).enumerated() {
        print("Page \(i+1), rotation \(p.rotation), crop \(p.bounds(for:.cropBox)), media \(p.bounds(for:.mediaBox))\n\(p.string ?? "[no text]")")
        for ann in p.annotations {
            let widget = ann.type == "Widget" ? " \(ann.fieldName ?? "?")=\(ann.widgetStringValue ?? "")" : ""
            print("  \(ann.type ?? "?") \(ann.bounds)\(widget) \(ann.contents ?? "")")
        }
    }
}
var failed = 0
func expect(_ condition: Bool, _ reason: String) { if !condition { failed += 1 }; print("\(condition ? "OK" : "FAIL")  \(reason)") }
func fields(_ doc: PDFDocument) -> Int {
    guard let raw = doc.documentRef, let catalog = raw.catalog else { return 0 }
    var form: CGPDFDictionaryRef?, array: CGPDFArrayRef?
    guard CGPDFDictionaryGetDictionary(catalog, "AcroForm", &form), let form,
          CGPDFDictionaryGetArray(form, "Fields", &array), let array else { return 0 }; return CGPDFArrayGetCount(array)
}
func overlaps(_ lhs: CGRect, _ rhs: CGRect) -> Bool { let i = lhs.intersection(rhs); return !i.isNull && i.width*i.height >= rhs.width*rhs.height*0.30 }
let docs = load(args[1]); inventory(docs)
if mode == "inspect" { exit(0) }
func checkInputs(_ doc: PDFDocument) {
    expect(doc.pageCount == 2, "two source pages")
    guard let front = doc.page(at:0), let back = doc.page(at:1) else { return }
    expect(front.string?.contains("FORM-A") == true && back.string?.contains("PHOTO-B") == true, "source order A,B")
    expect(back.rotation == 90 && back.bounds(for:.cropBox) == CGRect(x:12,y:18,width:404,height:534), "source crop and rotation")
    let term = doc.findString("付款期限 30 天", withOptions:[])
    expect(term.count == 1 && term.first?.string == "付款期限 30 天", "source text is searchable and selectable exactly")
    expect(doc.findString("275 元", withOptions:[]).count == 2, "two repeated amounts")
    let widgets = front.annotations.filter { $0.type == "Widget" }; expect(fields(doc) == 2, "two AcroForm root fields")
    expect(widgets.contains { $0.fieldName == "registration_name" && $0.widgetFieldType == .text && ($0.widgetStringValue ?? "").isEmpty }, "blank editable name")
    expect(widgets.contains { $0.fieldName == "registration_attend" && $0.widgetFieldType == .button && $0.buttonWidgetState == .offState }, "unchecked editable attendance")
    for (p,type,text) in [(front,"Text","导入样本便签"),(front,"Highlight","导入样本高亮"),(back,"Ink","导入样本笔迹")] {
        expect(p.annotations.filter { $0.type == type && $0.contents == text }.count == 1, "source contains \(text) once")
    }
}
checkInputs(docs)
if mode == "fixture" { exit(failed == 0 ? 0 : 1) }
let edited = load(args[2]), renderDir = URL(fileURLWithPath:args[4],isDirectory:true)
guard !FileManager.default.fileExists(atPath:renderDir.path) else { stop("Pass a new render directory") }
try FileManager.default.createDirectory(at:renderDir, withIntermediateDirectories:true)
let sourceSHA = try digest(args[1]), sharedSHA = try digest(args[3]), editSHA = try digest(args[2]); print("source \(sourceSHA)\nshared \(sharedSHA)\nedited \(editSHA)")
expect(sharedSHA == sourceSHA, "shared original SHA-256 equals source"); expect(editSHA != sourceSHA,"edited file differs from original")
inventory(edited); expect(edited.pageCount == 2, "edited page count")
guard let b = edited.page(at:0), let a = edited.page(at:1), let srcA = docs.page(at:0), let srcB = docs.page(at:1) else { exit(1) }
expect(b.string?.contains("PHOTO-B") == true && a.string?.contains("FORM-A") == true,"photo moved to first page")
expect(b.rotation == srcB.rotation && b.bounds(for:.cropBox) == srcB.bounds(for:.cropBox) && a.rotation == 0,"moved pages retain crop and rotation")
let term = edited.findString("付款期限 30 天",withOptions:[])
expect(term.count == 1 && term.first?.pages.first === a && term.first?.string == "付款期限 30 天", "external reader search/selection retains original term")
func comment(_ text: String, _ target: CGRect) {
    let all = pages(edited).flatMap(\.annotations).filter { ["Highlight","Text","Underline","StrikeOut"].contains($0.type ?? "") && $0.contents == text }
    expect(all.count == 1 && all.first?.page === a && all.contains { overlaps($0.bounds,target) }, "unique standard annotation on target: \(text)")
}
if let selected = term.first { comment("建议改为 15 天",selected.bounds(for:a)) }
let amounts = edited.findString("275 元",withOptions:[]).filter { $0.pages.first === a }.sorted { $0.bounds(for:a).midY > $1.bounds(for:a).midY }
expect(amounts.count == 2,"both amounts remain on form page"); if amounts.count == 2 { comment("请核对这一项",amounts[1].bounds(for:a)) }
for (orig,new,type,text) in [(srcA,a,"Highlight","导入样本高亮"),(srcA,a,"Text","导入样本便签"),(srcB,b,"Ink","导入样本笔迹")] {
    let ref = orig.annotations.first { $0.type == type && $0.contents == text }
    if type == "Highlight", let ref = ref {
        // A legacy Highlight with /Contents becomes an independent highlight and an anchored discussion.
        let highlights = new.annotations.filter { $0.type == "Highlight" && overlaps($0.bounds,ref.bounds) }
        expect(highlights.count == 1 && (highlights.first?.contents ?? "").isEmpty, "independent imported highlight remains once at original position")
        let discussions = pages(edited).flatMap(\.annotations).filter { $0.contents == text }
        expect(discussions.count == 1 && discussions.first?.type == "Underline" && discussions.first?.page === new && discussions.contains { overlaps($0.bounds,ref.bounds) }, "imported highlight comment retained once at original position")
    } else {
        let found = new.annotations.filter { $0.type == type && $0.contents == text }
        expect(found.count == 1 && ref != nil && found.contains { overlaps($0.bounds,ref!.bounds) },"imported annotation retained once in place: \(text)")
    }
}
let nameWidget = a.annotations.first { $0.type == "Widget" && $0.fieldName == "registration_name" }
expect(fields(edited) == 2 && nameWidget != nil && (nameWidget?.widgetStringValue ?? "").isEmpty, "no implicit form changes")
expect(a.annotations.contains { $0.fieldName == "registration_attend" && $0.buttonWidgetState == .offState }, "checkbox preserved")
expect(edited.findString("PRIVATE-V21-NOTE",withOptions:[]).isEmpty &&
       !pages(edited).flatMap(\.annotations).contains { $0.contents?.contains("PRIVATE-V21-NOTE") == true },
       "no private notes in text or annotations")
// Render in raw PDF page coordinates. PDFKit's draw includes widgets/annotations, unlike CGPDFPage draw alone.
// Use 2px/pt RGBx bytes and a white background, compare marked areas against this exact unedited source.
struct Raster {
    let width: Int, height: Int, bytes: [UInt8], cg: CGImage
    init(_ p: PDFPage) {
        let rotation = p.rotation; defer { p.rotation = rotation }; p.rotation = 0
        let r = p.bounds(for:.mediaBox); guard r.minX == 0, r.minY == 0, r.width == 432, r.height == 576 else { stop("Unexpected media box \(r)") }
        width = Int(r.width)*2; height = Int(r.height)*2
        let ctx = CGContext(data:nil,width:width,height:height,bitsPerComponent:8,bytesPerRow:width*4,space:CGColorSpace(name:CGColorSpace.sRGB)!,bitmapInfo:CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.noneSkipLast.rawValue)!
        ctx.setFillColor(gray:1,alpha:1); ctx.fill(CGRect(x:0,y:0,width:width,height:height)); ctx.scaleBy(x:2,y:2); p.draw(with:.mediaBox,to:ctx)
        bytes = Array(UnsafeBufferPointer(start:ctx.data!.assumingMemoryBound(to:UInt8.self),count:width*height*4)); cg = ctx.makeImage()!
    }
    func save(_ name:String) throws { try NSBitmapImageRep(cgImage:cg).representation(using:.png,properties:[:])!.write(to:renderDir.appendingPathComponent(name)) }
}
try Raster(srcA).save("original-form-unrotated.png")
try Raster(a).save("edited-form-unrotated.png")
try Raster(b).save("edited-attachment-unrotated.png")
print("Rendered evidence in \(renderDir.path).")
exit(failed == 0 ? 0 : 1)
