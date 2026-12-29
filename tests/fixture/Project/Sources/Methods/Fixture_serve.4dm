//%attributes = {"invisible":true}
// Headless SQL server for the fourd-jdbc test suite: seed one picture and one
// object (neither can be written through SQL), then serve until killed.
var $row : cs.TypesEntity
var $picture : Picture
var $svg : Text
If (ds.Types.get(1)=Null)
	$svg:=DOM Create XML Ref("svg"; "http://www.w3.org/2000/svg")
	DOM SET XML ATTRIBUTE($svg; "width"; 8; "height"; 8)
	SVG EXPORT TO PICTURE($svg; $picture; Own XML data source)
	CONVERT PICTURE($picture; ".png")
	$row:=ds.Types.new()
	$row.label:="seed"
	$row.photo:=$picture
	$row.extra:={rank: 1; name: "seed"}
	$row.save()
	// Every kind of value an object can hold.
	var $all; $inner : Object
	var $blob : Blob
	SET BLOB SIZE($blob; 3; 65)
	$inner:={deep: {deeper: "x"}; list: [1; "two"; Null; True; [2.5]; {a: 1}]}
	$all:={yes: True; no: False; nothing: Null; whole: 42; negative: -7; real: 1.25; large: 1e300; tiny: 1e-7}
	$all.big:=123456789012
	$all.text:="it's \"q\" \\ é日😀\n\t"+Char(1)
	$all.empty:=""
	$all.date:=!2024-02-29!
	$all.time:=?08:30:00?
	$all.inner:=$inner
	$all.none:={}
	$all.nolist:=[]
	$all[""]:="emptykey"
	$row:=ds.Types.new()
	$row.label:="object"
	$row.extra:=$all
	$row.save()
	$row:=ds.Types.new()
	$row.label:="binary object"
	$row.extra:={photo: $picture; data: $blob}
	$row.save()
End if
START SQL SERVER
LOG EVENT(Into system standard outputs; "fixture: sql server ok="+String(OK)+"\n")
While (True)
	DELAY PROCESS(Current process; 60)
End while
