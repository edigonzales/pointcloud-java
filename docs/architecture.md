# LAS- und LAZ-Verträge

## Lesen und Schreiben

| LAS-Version | Formate | LAS-Eingabe und -Ausgabe | LAZ-Eingabe |
| --- | --- | --- | --- |
| 1.2 | 0, 1, 2, 3 | Ja | Kompressor 2, Arithmetic Coder 0, Legacy-Items v2 |
| 1.4 | 6, 7, 8 | Ja | Kompressor 3, Arithmetic Coder 0, moderne Items v3 |

Die Signatur, Headerstruktur und Codec-Items entscheiden über das Dateiformat.
Waveform-Formate und deren Datenreferenzen, weitere Versions-/Formatkombinationen,
LAZ-Kompatibilitätsmodus und spezielle LASzip-EVLR-Referenzen werden abgelehnt.
Die Ausgabe ist LAS (`.las`). Die Formatmatrix ist durch kleine LAS- und
unabhängig erzeugte LAZ-Fixtures belegt.

`LasReader` besitzt einen FileChannel und einen wiederverwendeten
`PointBatch`. Ein Batch enthält vollständige Little-Endian-Records in
einem Byte-Array. Aufrufer können rohe signed XYZ, skalierte `double`-Werte
oder vollständige Records lesen. Der Reader darf die Daten beim nächsten
`readBatch()` überschreiben. Der Bytepuffer ist auf 8 MiB begrenzt. Der
Vorgabewert ist 32'768 Punkte, bei breiten Records verkleinert sich die
effektive Batchgrösse entsprechend. Reader und Writer gehören zum öffnenden
Thread. Reader, Writer und LAZ-Arena werden mit try-with-resources geschlossen.

Der Decoder verwendet eine explizit schliessbare, read-only Dateizuordnung.
Chunkgrenzen, Tabellenzählung und Gesamtlänge der Layer werden überprüft.
Die Tabelle ist auf 1'000'000 Chunks begrenzt. Adaptive Tabellen werden mit
32-Bit-Punktsummen interpretiert, während der Produktpfad Punktanzahlen und
Offsets als `long` führt. Ein Layer-Chunk darf bis zu 64 MiB komprimierte
Layerdaten vorhalten. Der LASzip-Abwesenheitsmarker für feste Chunks ist
sequenziell lesbar, wenn die deklarierte Recordanzahl genau am Ende des
Punktdatenbereichs erreicht wird.
Beliebige formal dekodierbare Bitfehler sind mit diesem Format strukturell
oft nicht erkennbar.

Mit `--laz-workers 1` liest die CLI seriell. Werte von 2 bis 4 erlauben
parallele Dekodierung indizierter LAZ-Chunks. Ein Worker besitzt seinen
Decoder und zwei wiederverwendete Punktpuffer. Alle Worker teilen die
einmal validierte Chunktabelle. Die Pipeline erhält die Chunks in
Dateireihenfolge und berechnet Statistik und LAS-Ausgabe in dieser
Reihenfolge. Die Workerzahl ist durch die Zahl verfügbarer Chunks begrenzt.
Der normale LAZ-Reader verarbeitet lokale COPC-Dateien über ihre
LAZ-Chunks in physischer Dateireihenfolge. Für räumlichen Zugriff auf
die Hierarchie dient [`readers.copc`](#lokale-copc-ausschnitte).

Unkomprimierte LAS-Dateien, LAZ-Dateien mit gültig fehlender Chunktabelle
oder weniger als zwei Chunks sowie Dateien mit einem dekodierten Chunk
über 8 MiB werden seriell gelesen. Bei LAS 1.4 gilt die 8-MiB-Grenze
zusätzlich für den komprimierten Chunkbereich, da der Decoder seine Layer
in Puffern hält. Bei vier Workern sind damit höchstens acht dekodierte
Chunkpuffer mit zusammen 64 MiB unterwegs. Decoderzustand, komprimierte
Layer, Chunktabelle und Dateizugriffe erhöhen den Prozessspeicher zusätzlich.
Beschädigte Chunktabellen führen zu einem Eingabefehler.

`LasWriter` übernimmt ausgewählte Records in der vom Aufrufer übergebenen
Reihenfolge und quantisiert sie nicht erneut. Version, Format und Scale/
Offset folgen der Quelle. Anzahl, Return-Zähler und Bounds werden aus
der Auswahl berechnet. In Format 6–8 sind die Legacy-Zähler null. Für eine
leere Ausgabe werden Null-Bounds geschrieben. `finish()` benötigt den
verifizierten Endzustand des Readers. Die vollständige Datei wird im
Zielverzeichnis temporär geschrieben und nach dem Headerabschluss
veröffentlicht. Ohne `--overwrite` veröffentlicht der Writer die LAS-Datei
per Hardlink im Zielverzeichnis. Das Dateisystem muss dafür Hardlinks
unterstützen. Mit `--overwrite` erfolgt ein atomarer Rename. Der Writer
lehnt Aliase der Eingabe ab. Die CLI schützt auch die Pipeline-Konfiguration
vor Überschreiben durch die LAS-Ausgabe.

Die CLI unterbricht einen aktiven Pipelinelauf bei regulärer JVM-
Beendigung. Der Shutdown-Hook wartet auf dessen Ressourcenschluss
und die Bereinigung des temporären Outputs. Bibliotheksaufrufe
verwenden die Interrupts des aufrufenden Threads.

## Metadaten

CRS- und Extra-Bytes-VLRs sowie gewöhnliche unbekannte VLRs und EVLRs
werden direkt aus der Quelle übertragen. Der LASzip-VLR entfällt. COPC-
und LAX-Indexdaten, die LAStools-Tile- und Originalbestandsrecords
(`LAStools` 10/20 und `lastools tile`) werden entfernt, weil sie sich auf
die ursprüngliche Punktanordnung oder den ursprünglichen Bestand beziehen.
Vorhandene externe Sidecar-Indizes werden weder gelesen noch erzeugt.
Bei EVLRs bleiben Rahmen und Nutzdaten erhalten und der Anfangsoffset
wird angepasst. Der Writer lädt grosse Nutzdaten nicht in den Heap und
interpretiert die Inhalte unbekannter Metadaten nicht.

`pointcloud info` zeigt die globale Headerkodierung, die Liste der VLRs und
EVLRs sowie direkt lesbare CRS-Angaben. Es liest EPSG-Codes aus den passenden
GeoTIFF-Schlüsseln und zeigt GeoTIFF-Zitate sowie vorhandenen WKT-Text. Die
Anzeige liest höchstens 65'535 Byte pro Projektionsrecord und kennzeichnet
gekürzten Text. [ASPRS LAS 1.4 R16](https://github.com/ASPRSorg/LAS/releases/tag/1.4.R16) ·
[OGC GeoTIFF 1.1](https://docs.ogc.org/is/19-008r4/19-008r4.html)

Für Rasterausgabe und DEM-Abfragen liest PointCloud Java die
`LASF_Projection`-Records aus VLRs und EVLRs mit maximal 65’535 Byte pro
verwendetem Record. WKT (2112) hat Vorrang. Auch ein unbekanntes WKT wird
nicht durch einen GeoKey-Code ersetzt. Ohne WKT werden Verzeichnis (34735),
Double-Parameter (34736) und ASCII-Parameter (34737) gemeinsam geprüft.
Doppelte Records, doppelte Schlüssel oder defekte Verweise führen zum Fehler.

CRS Java kennt horizontal EPSG:2056, 21781, 4326, 3857 und 25832 sowie
vertikal EPSG:5728 und 5729. Die Identifikation prüft neben IDs auch die
unterstützten Definitionsparameter. Für `info` und den LAS-Export ohne
Rasterverarbeitung bleibt die Auflösung optional.

## Pipelines

Ein JSON-Array oder `{"pipeline":[...]}` beschreibt eine lineare Pipeline.
Dateinamen sind relativ zum aktuellen Arbeitsverzeichnis. Stages werden
einsbasiert nummeriert. Typen, Optionen und die Ausdruckssyntax werden
vor dem Punktlauf geprüft. Dimensionsnamen werden am geöffneten
Punktformat geprüft.

| Stage | Optionen |
| --- | --- |
| `readers.las` | `filename` für eine lokale LAS-/LAZ-Datei. Als erste Stage ist der Dateiname auch direkt zulässig. |
| `readers.copc` | `filename` als lokaler COPC-Pfad oder HTTP(S)-URL und optionale inklusive 2D- oder 3D-`bounds` im Eingabe-CRS. [COPC-Ausschnitte](#lokale-copc-ausschnitte) |
| `filters.crop` | Genau eine Geometrieoption. `bounds` als `([xmin,xmax],[ymin,ymax])` mit optionalem dritten Z-Intervall oder `polygon` als einzelnes 2D-WKT-Polygon. Grenzen sind inklusiv. `outside: true` invertiert die Auswahl. |
| `filters.cross_section` | `start` und `end` als XY-Paare, `width` als Gesamtbreite. Wählt Originalpunkte in einem geraden, geschlossenen Streifen. [Querschnitte](#querschnitte-aus-originalpunkten) |
| `filters.expression` | `expression` enthält Dimensionsvergleiche mit endlichen Dezimalliteralen. Unterstützt sind `== != < <= > >=`, `!`, `&&`, `\|\|` und Klammern. Negation bindet vor UND, UND vor ODER. |
| `filters.decimation` | Ganzzahlige `step` (Standard 1), `offset` (Standard 0) und exklusives `limit` (optional). Zählung ab 0 über die Eingabe dieser Stage. |
| `filters.voxelcenternearestneighbor` | Positive, endliche XYZ-Kantenlänge `cell` (Standard 1,0) in den Koordinateneinheiten der Eingabe. [Voxel-Ausdünnung](#voxel-ausdünnung) |
| `filters.radius_outlier` | XYZ-Nachbarschaft mit `radius` und `min_k`. Stellt die binäre Dimension `Outlier` bereit. [Ausreissermarkierung](#ausreissermarkierung) |
| `filters.hag_dem` | `raster` für ein lokales GeoTIFF. Erzeugt `HeightAboveGround` für nachfolgende Ausdrücke, Statistiken und Raster. [Weitere Optionen](#höhe-über-grund) |
| `filters.hag_tin` | Gemeinsames TIN aus Bodenpunkten im selben Punktstrom. Erzeugt `HeightAboveGround` am Punkt-XY. [Optionen und Stützung](#höhe-über-grund-aus-bodenpunkten) |
| `filters.stats` | `dimensions` als kommaseparierte Liste der verfügbaren Dimensionen. Optional `count: "Classification"`. |
| `writers.las` | `filename` endet auf `.las`, `forward: "all"`, `compression: false` (Standard). `extra_dims: "all"` reicht die Originalrecords durch. Berechnete Werte lassen sich als [Höhe über Grund](#las-export-der-höhe-über-grund) oder [Ausreisserflag](#ausreissermarkierung) anhängen. |
| `writers.profile` | `filename` endet auf `.csv`. Genau eine vorgängige Querschnitts-Stage liefert die Profilachse. [CSV-Spalten](#querschnitte-aus-originalpunkten) |
| `writers.null` | Keine Optionen. Konsumiert den gefilterten Strom. |
| `writers.raster` | Float64-GeoTIFF. `filename` mit `.tif` oder `.tiff`, `binmode: true`, `resolution`, `origin_x`, `origin_y`, `width` und `height`. Optionen für Bandwahl, Dimension, Füllfenster, NoData und Kompression stehen unter [Rasterausgabe](#rasterausgabe). |
| `writers.dtm` | Float64-GeoTIFF aus einem Delaunay-Netz. `filename` mit `.tif` oder `.tiff`, `resolution`, `origin_x`, `origin_y`, `width` und `height`. Weitere Optionen unter [TIN-Terrainmodell](#tin-terrainmodell). |

`polygon` verwendet die XY-Koordinaten im CRS der Eingabedatei.
JTS liest und validiert das Polygon beim Aufbau der Filterstage. Punkte
auf der Aussenkante und auf Lochrändern gelten als ausgewählt.
Punkte im Inneren eines Lochs gelten als ausserhalb. Das Polygon muss
gültig und nicht leer sein. Alle ausgewählten Rohrecords und übertragbaren
Metadaten bleiben in der LAS-Ausgabe erhalten.

Ausdrücke und Statistik akzeptieren `X`, `Y`, `Z`, `Intensity`,
`Classification`, `ReturnNumber`, `NumberOfReturns`, `Synthetic`,
`KeyPoint`, `Withheld`, `Overlap` sowie formatabhängig
`GpsTime`, `Red`, `Green`, `Blue`, `Infrared`. Statistik wird dort
erhoben, wo die Stage steht. Der laufende Mittelwert und das zweite
zentrale Moment folgen derselben stabilen Online-Formel wie PDAL.
Varianz und Standardabweichung sind Stichprobenwerte. Ein einziger
Punkt hat undefinierte Stichprobenstreuung. Die JSON-Ausgabe verwendet
`null` für undefinierte und nicht endliche Werte. NaN zählt als Probe,
kann die Extrema nicht ändern und macht die laufenden Momente undefiniert.
Bei leerer Auswahl sind alle fünf statistischen Werte `null`.

Die vier Flags haben die Werte 0 und 1. In den Formaten 0–3
wird die alte Überlappungsklasse 12 als `Classification == 0` und
`Overlap == 1` ausgewertet. In den Formaten 6–8 wird Overlap aus
dem separaten Flag gelesen. `PointBatch.classification()` liefert den
kodierten Klassenwert. Die LAS-Ausgabe erhält die Originalrecords.
[PDAL 2.10.2 LasReader](https://github.com/PDAL/PDAL/blob/2.10.2/io/LasReader.cpp)

`pointcloud pipeline` schreibt `pointsRead`, `pointsSelected`,
`pointsWritten` und `statistics` als JSON auf stdout beziehungsweise in
den mit `--metadata` angegebenen Pfad. Jede Statistikstage enthält
`stage` und `dimensions` mit `name`, `count`, `minimum`, `maximum`,
`average`, `variance` und `stddev`. Mit `count: "Classification"`
enthält die Statistik für `Classification` zusätzlich `bins`, etwa
`{"0": 3, "2": 27}`. Die Klassenschlüssel stehen in numerischer
Reihenfolge. Die Häufigkeiten sind 64-Bit-Zähler. Eine leere Selektion
ergibt `{}`. Bei `writers.null` ist
`pointsWritten` gleich 0 und `pointsSelected` die Anzahl konsumierter
Punkte. `--laz-workers` wählt die maximale Zahl der LAZ-Decoder-Worker
(Standard 1). Im Parallelbetrieb bestimmt die Datei die Chunkgrösse.
`--batch-size` wählt die Batchgrösse für die serielle Verarbeitung.
`--overwrite` erlaubt das Ersetzen vorhandener Ziele.
`pointcloud --diagnostics ...` aktiviert Stacktraces.

### Lokale COPC-Ausschnitte

`readers.copc` nutzt die COPC-1.0-Hierarchie und den bestehenden
LAZ-1.4-Decoder für Punktformate 6–8. `bounds` hat dieselbe inklusive
Box-Syntax wie bei `filters.crop`. Die Stage verwendet alle Ebenen des
Octrees. Ohne `bounds` übergibt sie alle Punkte. Ein Fenster ohne Treffer
ergibt eine reguläre leere Auswahl.

Der Reader gleicht den Index mit der LASzip-Chunktabelle ab. Die
Hierarchie ist auf 64 MiB begrenzt, für die Chunktabelle gilt die
Million-Chunks-Grenze. Berührende Knoten sind Kandidaten. Der Reader
dekodiert die gewählten Chunks in physischer Dateireihenfolge.
Die exakten Grenzen werden einmal mit der LAS-Skalierung samt
Double-Rundung auf ganzzahlige Rohkoordinaten abgebildet. Der
Decoder prüft diese vor dem Packen der Treffer als LAS-Records. Zu grosse
Parallel-Chunks werden seriell in den üblichen begrenzten Batches
gelesen. EOF bestätigt das erfolgreiche Lesen der gewählten Chunks.

`pointsRead` zählt die Punkte, die nach der Bounds-Prüfung in die
Pipeline gelangen. `--diagnostics` meldet auf stderr die Zahl der
Kandidatenchunks, ihrer Punkte und ihrer komprimierten Bytes. Diese
Bytes beschreiben den Umfang der Chunk-Auswahl.

Die unterstützte Teilmenge verwendet dieselben Optionen
`filename` und `bounds` wie PDAL. Java behält die physische
Dateireihenfolge auch bei paralleler Dekodierung. Die unabhängige
PDAL-Abnahme vergleicht die Auswahl einschliesslich der Häufigkeit
gleicher Rohrecords. [PDAL-Reader](https://pdal.org/en/stable/stages/readers.copc.html)

### COPC-Ausschnitte über HTTPS

Die erste `readers.copc`-Stage akzeptiert HTTP(S)-URLs im selben Feld
`filename`. Das [St. Galler Beispiel](../examples/copc-stgallen-https.json)
schreibt seine Ausgabe lokal. Ohne `bounds` werden alle Punkt-Chunks
in begrenzten Bereichen gelesen. `Pipeline.inputUri()` liefert die URI
einer lokalen oder entfernten Quelle. `Pipeline.input()` liefert bei
HTTP(S) `null`.

Der Server muss Teilantworten mit Status `206`, exaktem `Content-Range`
und einem starken `ETag` für den ersten Abruf liefern. Weitere Abrufe
verwenden `If-Match` für dieselbe Dateiversion. `200`, ein geänderter
Validator oder ein widersprüchlicher Bytebereich ergibt einen Fehler.
Beim Öffnen sind bis zu drei Weiterleitungen erlaubt. Eine Weiterleitung
von HTTPS zu HTTP wird abgewiesen. Signierte URLs können Query-Parameter
enthalten. Diagnose- und Fehlermeldungen blenden diese Werte aus.

Nach vollständiger Indexprüfung werden direkt benachbarte Kandidaten
zu Gruppen mit je höchstens 8 MiB komprimierten und dekodierten
Punktdaten zusammengefasst. `--laz-workers 4` erlaubt bis zu vier
gleichzeitige Abrufe. Ein Worker bleibt der Standard. Bei einem grösseren
gültigen Chunk läuft die Dekodierung seriell. Die Antwort wird in
Teilabrufen von höchstens 8 MiB empfangen. Beide Voxel-Durchläufe
verwenden dieselbe Dateiversion und den schon geprüften Index.

Pro Abruf gelten 10 Sekunden für den Verbindungsaufbau und 30 Sekunden
für die vollständige Antwort. Bei Transportfehler, Zeitablauf oder
Status `502`, `503` oder `504` kann die Quelle einmal neu anfragen.
Die Meldung `COPC HTTP` unter `--diagnostics` zählt die von der Quelle
gestarteten GETs, Wiederholungen und empfangenen Antwortbytes getrennt
nach Metadaten und Punktdaten. Fehler beim Lesen von Punktdaten oder
beim Übernehmen von LAS-Metadaten beenden den Lauf vor Veröffentlichung
von Ergebnis und JSON-Metadaten.

### Querschnitte aus Originalpunkten

`filters.cross_section` erwartet zwei verschiedene endliche XY-Paare
und eine positive endliche Gesamtbreite. Alle Angaben verwenden die
kartesischen XY-Einheiten der Quelle. Der Streifen reicht seitlich je eine
halbe Breite von der gerichteten Achse weg. Die Seiten und die senkrechten
Stirnkanten gehören zur Auswahl. Die Geometrie wird mit Double-Präzision
geprüft. Achse und Breite müssen in der Rechnung darstellbar sein.

Für eine LAS-Arbeitskopie schreibt `writers.las` mit `forward: "all"` und
`extra_dims: "all"` die ausgewählten Originalrecords in Dateireihenfolge.
Für die Profilauswertung schreibt `writers.profile` in einem separaten Lauf
eine UTF-8-CSV mit einer Zeile je ausgewähltem Record, in derselben Reihenfolge.
Die Spalten lauten
`station,offset,x,y,z,classification,intensity,return_number,number_of_returns`.
`station` ist die Distanz vom Start entlang der Achse. `offset` ist links
der Achse positiv. `x,y,z` sind die skalierten Originalkoordinaten und
`classification` ist der kodierte LAS-Klassenwert. Die CSV interpoliert
keine Höhen und verwendet einen Dezimalpunkt.

Ist eine HAG-Stage vorhanden, folgt die Spalte `height_above_ground`.
Ein expliziter HAG-Ersatzwert wird als jeweiliger Zahlenwert ausgegeben.
Ein fehlender Wert ergibt ein leeres Feld, sofern die vorgängige Stage
den Punkt weitergibt. Bei leerer Punktwahl bleibt die Kopfzeile.
`pointsWritten` zählt die Datenzeilen. CSV und JSON-Metadaten nutzen
die transaktionale Veröffentlichung nach geprüftem Dateiende.

PDAL 2.10.2 bildet die Auswahl mit einem gleichwertigen
`filters.crop`-Rechteck ab. In COPC-Pipelines kann `readers.copc.bounds`
den Abruf auf das umschliessende Rechteck begrenzen. Die
[St. Galler Pipeline](../examples/cross-section-stgallen.json) zeigt
die konservative Reader-Box und den anschliessenden genauen Schnitt.
[PDAL-Crop](https://pdal.io/en/stable/stages/filters.crop.html)

### Ausreissermarkierung

`filters.radius_outlier` prüft für jeden eingehenden Record die Anzahl
anderer Records mit einem XYZ-Abstand kleiner als `radius`. Der Radius
ist positiv und endlich in gemeinsamen kartesischen XYZ-Einheiten
angegeben. Standard sind `radius: 1.0` und `min_k: 2`. `min_k` ist eine
nichtnegative Ganzzahl. Weitere Records an identischen XYZ zählen einzeln.
Punkte mit zu wenigen Nachbarn erhalten `Outlier = 1`, übrige Punkte `0`.

Der Vorlauf übernimmt alle Punkte nach den vorgängigen Filtern, bis zu
vier Millionen Records. Bei einem Zuschnitt mit Stützrand zuerst die
Nachbarschaft im gepufferten Ausschnitt prüfen und danach auf den Kern
zuschneiden. Der zweite Durchlauf liefert die Originalrecords in
Dateireihenfolge. `outlier.pointsEvaluated` und `outlier.pointsMarked`
zählen die Punkte an der Radius-Stage. `pointsRead` zählt die Quelle einmal.

`Outlier` steht nach der Stage für Ausdrücke und Statistik zur Verfügung.
`extra_dims: "Outlier=uint8"` hängt einen Typ-1-Deskriptor im LAS-Extra-Bytes-VLR
und ein Byte pro Record an. Vorhandene Flags, Klassen und Extra Bytes
bleiben erhalten. Ein bereits deklariertes Extra Byte namens `Outlier`
führt bei erneutem Anhängen zu einem Fehler. Nach erneutem Einlesen
reicht `extra_dims: "all"` den gespeicherten Wert durch. Für den Zugriff
im LAS-1.2-Reader von PDAL dient `use_eb_vlr: true`.

Eine Pipeline kann eine Radius-Stage und `filters.hag_dem` enthalten.
Für die Kombination mit `filters.hag_tin` oder Voxel-Ausdünnung dient
eine separat geschriebene LAS als Zwischenergebnis. Das
[Riedholzer Beispiel](../examples/radius-outlier-riedholz.json) exportiert
alle Markierungen. Für eine bereinigte Arbeitskopie die Kernauswahl um
`&& Outlier == 0` ergänzen und `extra_dims: "all"` setzen.

PDAL 2.10.2 `filters.outlier` mit `method: "radius"` verwendet dieselbe
offene Radiusgrenze und schreibt die Markierung in `Classification`.
Bei einer vollständig isolierten Auswahl gibt PDAL die ursprünglichen
Klassen zurück. Java markiert in diesem Fall jeden Record mit `1`.
[PDAL-Quellcode](https://github.com/PDAL/PDAL/blob/2.10.2/filters/OutlierFilter.cpp#L72-L89)

### Voxel-Ausdünnung

Pro belegtem XYZ-Würfel bleibt der Originalrecord mit dem kleinsten
quadrierten Abstand zum Zentrum. Bei Gleichstand gewinnt der erste
Punkt in Dateireihenfolge. Das Gitter beginnt beim kleinsten X, Y und Z
der Punkte, die die Stage erreichen. Ein vorgängiger Crop oder
Klassenfilter ändert damit gegebenenfalls Gitterursprung und Auswahl.
Separat zugeschnittene Kacheln können unterschiedliche Gitter haben.
Das [Riedholz-Beispiel](../examples/voxel-riedholz-ground.json) schränkt
die Anwendung auf gültige Bodenpunkte ein.

Java wählt nach der Regel von PDAL 2.10.2 und gibt die Gewinner in
Dateireihenfolge an die weitere Pipeline. PDAL gibt in Reihenfolge der
Voxelindizes Y, X und Z aus. Die Reihenfolge wirkt sich bei nachfolgender
`filters.decimation` aus. Der PDAL-Referenzlauf benötigt `--nostream`.
[PDAL-Quellcode](https://github.com/PDAL/PDAL/blob/2.10.2/filters/VoxelCenterNearestNeighborFilter.cpp#L57-L102)

Pro Pipeline ist eine Voxel-Stage zulässig. Sie liest die Datei zweimal
und hält bis zu eine Million Gewinner mit zusammen höchstens 128 MiB
Punktdaten im Speicher. Das Limit umfasst die aufbewahrten Rohrecords
und gegebenenfalls deren zuvor berechnete Höhen über Grund. Die
Indexstruktur und die Reader-Puffer benötigen zusätzlichen Speicher.
Grenzüberschreitungen und nicht darstellbare Indizes oder Abstände
ergeben einen Stagefehler. `pointsRead` zählt die Quelle einmal und
die Statistik vor der Stage wird einmal erhoben. `--diagnostics` meldet
die Zeiten der beiden Durchläufe und der anschliessenden Ausgabe auf
stderr.

### Veröffentlichung der Ergebnisse

Mit `--metadata` schreibt die CLI zuerst das JSON in eine temporäre Datei.
Sie veröffentlicht die Metadaten vor der LAS- oder GeoTIFF-Datei.
Schlägt der Abschluss der Ausgabe fehl, entfernt sie die neuen Metadaten
oder stellt die vorherige Datei wieder her. Die Veröffentlichung erfolgt in zwei Dateisystemoperationen.

Im Bibliotheksaufruf verwendet `Pipeline.read(Path.of("examples/stats.json"))`
dieselbe Konfiguration. `pipeline.run(32_768, false)` liefert das
typisierte Ergebnis. Ein erneuter Aufruf erstellt frischen Stage-Zustand.

### Rasterausgabe

`writers.raster` rastert ausgewählte Werte der gefilterten Punkte in ein explizites,
nordorientiertes XY-Gitter mit höchstens 1'000'000 Zellen. `resolution` ist
die Zellbreite in den Einheiten des horizontalen CRS. Der Ursprung ist
die linke untere Ecke. Linker und unterer Rand sind inklusive, rechter und
oberer Rand exklusiv. Innere Zellgrenzen gehören zur östlichen beziehungsweise
nördlichen Zelle. Auch eine leere Selektion schreibt das vollständige Gitter.

`output_type` wählt eine kommaseparierte Teilmenge der Bänder. Die gewählten
Bänder stehen im GeoTIFF in der Reihenfolge `min,max,mean,count,stdev`.
Standard sind `min,max,mean,count`. `stdev` gibt die
Populationsstandardabweichung der Zellwerte an. Bei einem einzigen Punkt
beträgt sie 0.

Ein DTM oder ein Raster mit absoluten Z-Werten (`min`, `max`, `mean`,
`p50`, `p90`) übernimmt den deklarierten vertikalen EPSG-Code der Quelle.
Ein ungeklärtes vertikales CRS oder Datum verhindert auch die Ausgabe
von Höhenstreuungen. HAG, Streuung,
Anzahl, Anteile, Intensität und Stützmaske begründen für sich kein
vertikales CRS. Die Bandeinheit ist `1` für Anzahl, Anteile und Stützmaske.
Für Höhen und ihre Streuung steht `m` nur bei bekanntem Höhen-CRS oder
explizitem Metereintrag (GeoKey 4099). Andere explizite Höheneinheiten
werden nicht umgerechnet und führen bei Höhenausgaben zu einem Fehler.
Ohne Angabe sowie bei Intensität bleibt die Bandeinheit offen.

`p50` und `p90` geben exakte Zellperzentile für die gewählte Dimension aus.
Die Bänder folgen auf die regulären Bänder in der Reihenfolge aus
`output_type`. Bei `height_thresholds` folgen danach die Anteilsbänder.
Der nullbasierte Rang ist `(p / 100) × (n − 1)`. Bei einem ganzzahligen
Rang gilt der entsprechende sortierte Wert. Sonst interpoliert die
Stage linear zwischen den beiden benachbarten Werten. Bei HAG-Perzentilen
ist `nodata_hag` unzulässig. Die Stage hält je eingerastertem Punkt
einen Messwert und erlaubt in diesem Modus bis zu 4'000'000 Werte.
Leere Zellen erhalten in diesen Bändern auch bei einem Füllfenster NoData.

`dimension` wählt `Z` (Standard), den vorzeichenlosen LAS-Rohwert
`Intensity` oder `HeightAboveGround` nach `filters.hag_dem`.
Der Ausgabetyp ist `double` (Float64). `compression` akzeptiert
`none` (Standard) und das verlustfreie `deflate`.

`window_size` ist der maximale Abstand in Rasterzellen je Zeilen- oder
Spaltenrichtung. `0` ist der Standard. Bei einem positiven Wert erhält eine
leere Zelle einen gewichteten Mittelwert aus ursprünglich gemessenen Nachbarn,
separat für jedes ausgewählte Statistikband. Das Gewicht ist der Kehrwert
des grösseren Zeilen- oder Spaltenabstands. Bei Fenster 1 sind alle bis zu
acht Nachbarn gleich gewichtet. Die Suche endet am Gitterrand. Die Laufzeit
wächst mit der Zahl der leeren Zellen und der geprüften Fensterfläche.
`count` zählt die direkt eingerasterten Punkte, mit 0 in leeren oder
interpolierten Zellen.

`nodata` setzt die gemeinsame endliche GeoTIFF-Kennung (Standard `-9999`).
Zellen ohne Messung und ohne geeignete Nachbarn erhalten diese Kennung
in den gewählten Statistikbändern. Bei ausgewähltem `count` muss sie
ungleich 0 sein. Eine Übereinstimmung mit einem gültigen Mess- oder Füllwert
führt vor der Veröffentlichung zu einem Fehler.

CRS Java identifiziert die horizontale Definition aus dem LAS-WKT oder
den GeoKeys. Raster Java schreibt gekachelte GeoTIFFs mit `PixelIsArea` und die unveränderten
XY-Koordinaten der Eingabe. Ein ungeklärtes horizontales CRS ist ein Stagefehler.

`pointsSelected` zählt alle Punkte nach dem letzten Filter.
`pointsBinned` zählt die davon ins Gitter gefallenen Punkte.
`pointsWritten` bleibt bei einer Rasterausgabe 0. Die CLI veröffentlicht
das GeoTIFF nach verifiziertem Dateiende.

Das [Solothurner Kronenhöhenmodell](../examples/chm-solothurn-forest.json)
rastert ausgewählte Vegetationspunkte ab 5 m Höhe über Grund.
`output_type: "max,count"` liefert die grösste gemessene relative Höhe
und die Zahl der Stützpunkte pro 0,5-m-Zelle. Unbelegte Zellen erhalten
NoData im Höhenband und 0 im Zählband.

Mit `height_thresholds` hängt `writers.raster` für jede Schwelle ein
Float64-Band `fraction_above_<Schwelle>` an die regulären Bänder an.
Die Option akzeptiert eine bis acht endliche, strikt aufsteigende
Zahlen in der Z-Einheit der Eingabe. Sie setzt `dimension: "HeightAboveGround"`,
ein vorgängiges `filters.hag_dem` und ein `count`-Band voraus. HAG muss
für jedes verarbeitete Echo vorliegen. `nodata_hag` ist in diesem Modus
unzulässig, da ein endlicher Ersatzwert als Höhe in die Zählung eingehen würde.

Der Anteil von 0 bis 1 entspricht der Zahl der Echos **strikt über** der
Schwelle geteilt durch `count`. Der Nenner zählt alle nach den Filtern
in die Zelle fallenden Echos. Eine Zelle mit Echos bis zur Schwellenhöhe
hat Anteil 0. Ohne Echos steht im Zählband 0 und in den Anteilsbändern
NoData. Ein Füllfenster interpoliert nur die regulären Statistikbänder.
Das [Riedholzer Beispiel](../examples/height-thresholds-riedholz.json)
verwendet Erstreflexionen der Boden- und Vegetationsklassen 2–5 und
Schwellen von 0,5 m, 2 m und 5 m.

Für bestehende Java-Pipelines mit `"type": "writers.gdal"` reicht es,
den Typ der letzten Stage auf `"type": "writers.raster"` zu setzen.
Die Stage-Optionen sind direkt übertragbar.

Bei Perzentilen verlangt PDAL 2.10.2 den Standardmodus `--nostream`.
Der Referenzvergleich verwendet `window_size: 0`. Bei einem positiven
Fenster kann PDAL leere Perzentilzellen mit Nachbardaten als 0 ausgeben.
[PDAL-Rasterwriter](https://github.com/PDAL/PDAL/blob/2.10.2/io/GDALWriter.cpp#L188-L201) ·
[PDAL-Füllregel](https://github.com/PDAL/PDAL/blob/2.10.2/io/private/GDALGrid.cpp#L525-L622)

## TIN-Terrainmodell

`writers.dtm` interpoliert Z linear in der Mitte jeder Zelle. Die
Zellgeometrie ist nordorientiert (`PixelIsArea`), mit Ursprung an der
linken unteren Ecke. Das GeoTIFF enthält das Float64-Band `elevation`
und das projizierte horizontale CRS der LAS-Datei. Die Z-Werte behalten
Einheit und Höhenbezug der Eingabe. Für Bodenmodelle wählt ein
vorgelagerter Filter die Bodenpunkte. Ein Rand um das Zielgitter kann
zusätzliche Stützpunkte beisteuern.

Die erste ausgewählte Höhe je rohem LAS-XY gewinnt. Bei gleichen positiven
X- und Y-Skalen und höchstens 35'000 Rohkoordinateneinheiten Spannweite pro
Achse baut `writers.dtm` das Delaunay-Netz mit Delaunator auf. Massgebend
sind die ausgewählten, deduplizierten Stützpunkte. In den übrigen Fällen
übernimmt SemiVirtual-Tinfour 2.1.9. Beide Wege verwenden dieselbe
Rasterisierung und dieselbe Ersatzregel für unbelegte Zellen. Die Höhen
werden separat als Double geführt.
Bis zu 1'000'000 ausgewählte Punkte vor der Deduplizierung und 1'000'000
Rasterzellen sind zulässig. Das Dreiecksnetz benötigt mindestens drei
unterschiedliche, nicht kollineare Stützpunkte.

`max_triangle_edge_length` begrenzt optional alle drei XY-Kanten eines
Dreiecks in den horizontalen CRS-Einheiten. Das Limit ist positiv und
inklusiv. Ist die Option weggelassen, kann das Netz auch weit auseinander
liegende Bodenpunkte verbinden. Ausserhalb der Hülle und bei verworfenen
Dreiecken bleibt `nodata` (endlicher Wert, Standard `-9999`). Ein
gültiger interpolierter Wert, der mit der NoData-Kennung kollidiert,
führt vor Veröffentlichung zu einem Fehler. `compression` akzeptiert
`none` (Standard) und `deflate`.

Mit `fill_nodata: "nearest"` erhält jede unbelegte Zelle den Z-Wert
des nächstgelegenen ausgewählten Stützpunkts. Die Distanz wird in XY
ab der Zellmitte gemessen. Bei Gleichstand gewinnt der erste Punkt
in Dateireihenfolge. Das gilt ausserhalb der konvexen Hülle und
bei durch das Kantenlimit verworfenen Dreiecken. Bereits interpolierte
Höhen bleiben erhalten. Der räumliche Index entsteht erst bei
der ersten unbelegten Zelle nach Freigabe der Dreiecke. Mit einem,
zwei oder nur kollinearen Stützpunkten füllt die Suche das gesamte
Raster. Bei leerer Selektion meldet der Writer einen Fehler.

Im vollständigen Modus enthält jede veröffentlichte Zelle eine
endliche Höhe. Das GeoTIFF hat keinen NoData-Tag. Ein konfigurierter
`nodata`-Wert bleibt in diesem Modus ohne Auswirkung auf die Ausgabe.

`support_filename` schreibt optional ein separates `.tif` oder `.tiff`
mit einem UInt8-Band `support`. Gitter, horizontales CRS und Kompression
entsprechen dem Höhenraster. Alle drei Kategorien sind gültige Pixelwerte.

| Wert | Herkunft der Geländehöhe |
| --- | --- |
| `0` | Unbelegte Zelle |
| `1` | Interpolation in einem zulässigen TIN-Dreieck |
| `2` | Höhe des nächstgelegenen ausgewählten Stützpunkts |

Mit `fill_nodata: "nearest"` enthält die Maske nur `1` und `2`. Die
Option beeinflusst weder die Geländehöhen noch die JSON-Metadaten.
Beide GeoTIFFs werden je Datei atomar veröffentlicht. Scheitert die
Veröffentlichung des Höhenrasters, wird die Maske zurückgesetzt.
[Stadtbeispiel mit Stützmaske](../examples/dtm-solothurn-urban-support.json)

Die JSON-Metadaten zählen unter `dtm` die eindeutigen Stützpunkte
(`supportPoints`) und die gültigen beziehungsweise unbelegten Zellen
(`cellsCovered` und `cellsNoData`). Im vollständigen Modus zählt
`cellsFilledNearest` die ergänzten Zellen und `cellsNoData` ist 0.
`pointsSelected` zählt alle
selektierten Punkte vor der Deduplizierung, `pointsWritten` ist 0.

## Höhe über Grund

`filters.hag_dem` berechnet `HeightAboveGround = Z - DEM(X,Y)` als
Double. Pro Pipeline ist eine HAG-Stage zulässig. Nachfolgende
`filters.expression` und `filters.stats` können auf die Dimension
zugreifen. Die LAS-Ausgabe enthält die ausgewählten Originalrecords
mit ihren bisherigen Dimensionen und Extra Bytes.

Das lokale, nordorientierte GeoTIFF wird in Originalauflösung ausgelesen.
`band` zählt ab 1 und hat den Standardwert 1. Das ausgewählte Band darf
bis zu 4 Millionen Zellen enthalten. Der Filter verwendet den Wert der
Zelle am Punkt-XY. West und Nord sind inklusive, Ost und Süd exklusiv.
Die Daten müssen horizontal dasselbe CRS und dieselbe Achsenreihenfolge
haben. Der Höhenbezug und die Z-Einheit müssen ebenfalls übereinstimmen.
Deklarierte Konflikte meldet die Stage als Fehler. Wenn Quellen den
Höhenbezug offenlassen, stellt der Aufrufer dessen Übereinstimmung sicher.

CRS Java vergleicht die LAS-Definition mit den GeoKeys des DEM. Beide
horizontalen Systeme müssen im Katalog übereinstimmen. Das gerundete
LV95-WKT von PDAL wird unterstützt. Sind beide Höhenbezüge deklariert,
müssen sie ebenfalls übereinstimmen. Ein ungeklärtes vertikales CRS,
ein isoliertes Höhendatum oder eine explizit andere Einheit als Meter
führt zu einem Fehler. Ohne Angabe erfolgt keine Einheitenumrechnung.

Raster Java liest das gewählte Band einmal und schliesst die Datei vor
der Verarbeitung der Punkte. Der Filter prüft NoData und nicht endliche
Werte im Rohband. Für gültige Zellen gilt `Höhe = Rohwert × Scale + Offset`
mit den Bandvorgaben 1 und 0. Fehlen beide Bandattribute bei einem
einbandigen DEM mit vertikalem CRS, gilt die GeoTIFF-Z-Abbildung.
Das Paar (0, 0) bedeutet hier keine Abbildung. Bei (0, 10) haben alle
gültigen Zellen die Höhe 10. Ein Überlauf ist ein Fehler. Die Abfrage
verwendet die unveränderten Punkt-XY im ursprünglichen Gitter.

- `zero_ground` hat Standardwert `true` und setzt Bodenpunkte vor der
  Rasterabfrage auf 0. `class` bestimmt die Bodenklasse, Standardwert 2.
- `min_clamp` und `max_clamp` begrenzen gültige Differenzen optional.
  Ohne Grenzen bleiben vorzeichenbehaftete Höhen erhalten.
- Ein endlicher `nodata_hag` ist der Ersatzwert für NoData und fehlende
  Rasterabdeckung. Ohne ihn liefert die Stage dort einen Fehler.

Der [Solothurn-Workflow](../examples/hag-dem-solothurn-urban.json)
verwendet das vollständige Stadt-DTM. Er wählt Vegetationspunkte über
5 m und exportiert deren Originalrecords mit zusätzlicher Höhe über Grund.

### Höhe über Grund aus Bodenpunkten

`filters.hag_tin` berechnet `HeightAboveGround = Z − TIN(X,Y)`.
Die Stage baut im Vorlauf ein gemeinsames Delaunay-Netz aus den
eingehenden Bodenpunkten. Die zweite Lesung berechnet die Höhen in
Originalreihenfolge. Vorgängige Filter bestimmen den Stützbereich.
Zuschnitt auf den Zielausschnitt und Auswahl der Vegetation erfolgen
nach der Stage, damit Bodenpunkte im Stützrand verfügbar bleiben.

- `class` legt die Bodenklasse fest. Standard ist `2`. Nur Punkte
  dieser Klasse mit `Withheld == 0` stützen das TIN und erhalten HAG `0`.
- `max_triangle_edge_length` schliesst Dreiecke mit längeren Kanten
  aus. Die Länge ist in den kartesischen XY-Einheiten der Eingabe
  angegeben. Ohne Limit reicht die Interpolation bis zur konvexen Hülle.
- `nodata_hag` gibt optional einen endlichen Wert für fehlende Stützung
  an. Der Aufrufer kann diesen mit `filters.expression` gezielt auswählen
  oder vor der Statistik entfernen. Fehlt der Ersatzwert, bricht die Stage
  beim ersten ungestützten Punkt ab. Eine Kollision mit einem gültigen
  HAG-Wert ergibt einen Fehler. HAG-Perzentile und HAG-Schwellenanteile im
  Rasterwriter erfordern einen Lauf ohne `nodata_hag`.

Das TIN verwendet bei identischen LAS-Roh-XY den ersten Bodenrecord.
An gemeinsamen Kanten genügt ein zulässiges angrenzendes Dreieck. Die
Stage unterstützt bis zu eine Million Bodenrecords vor der Deduplizierung.
Sie benötigt mindestens drei nicht kollineare Stützpunkte. `hagTin` im
JSON enthält `groundPoints`, `uniqueGroundPoints` und `pointsWithoutSupport`
vor nachfolgenden Filtern. `pointsRead` zählt die Quelle einmal.
`--diagnostics` meldet die Zeiten für Vorlauf, TIN-Aufbau und zweiten
Durchlauf inklusive Ausgabe. Eine Pipeline mit `filters.hag_tin` kann
keine weitere HAG-Stage und keine Voxel-Ausdünnung enthalten.

Das [Riedholzer Beispiel](../examples/hag-tin-riedholz.json) schreibt
Bodennormalisierung für Vegetationspunkte und kennzeichnet fehlende
Stützung mit `-9999`. PDALs Vergleichsfilter `filters.hag_delaunay`
trianguliert die nächste Umgebung jedes Abfragepunkts und kann bei
fehlender Überdeckung die Höhe des nächsten Bodenpunkts verwenden.
[PDAL-Quellcode 2.10.2](https://github.com/PDAL/PDAL/blob/2.10.2/filters/HagDelaunayFilter.cpp#L50-L89)

### LAS-Export der Höhe über Grund

`extra_dims: "HeightAboveGround=double"` aktiviert den Export nach
`filters.hag_dem` oder `filters.hag_tin`. `HeightAboveGround=float64` ist ein Alias. Jeder
ausgewählte Record erhält acht Little-Endian-Bytes hinter seinen
Originalbytes. Der Writer übernimmt LAS-Version, Punktformat,
Quantisierung und Reihenfolge. Er ergänzt den Double-Deskriptor vom
Typ 10 im VLR `LASF_Spec/4`. Vorhandene Deskriptoren werden übernommen.
Unbeschriebene Originalbytes erhalten vor dem neuen Attribut
Typ-0-Deskriptoren mit je höchstens 255 Bytes.

Für den Export ist höchstens ein vorhandener Extra-Bytes-VLR zulässig.
Ein gleichnamiges Attribut, ein Extra-Bytes-EVLR, ungültige Deskriptoren
und Überschreitungen der LAS-Feldgrenzen führen zu einem Writerfehler.
`extra_dims: "all"` übernimmt auch beim Wiedereinlesen die gespeicherten
HAG-Bytes. Für Ausdrücke und Statistik berechnet `filters.hag_dem` die
Dimension weiterhin aus dem angegebenen DEM.

## Kompatibilität mit PDAL 2.10.2

- Für einen Vergleich von HAG mit vorzeichenbehafteten Höhen setzt PDAL
  eine explizite negative `min_clamp`-Grenze. Java meldet fehlende
  DEM-Werte standardmässig als Fehler. Bei getaggtem NoData gilt die
  analytische Java-Referenz, da PDAL 2.10.2 in unserer GeoTIFF-Probe
  den NoData-Wert als Höhe verrechnet hat.
  [PDAL HAG-Implementierung](https://github.com/PDAL/PDAL/blob/2.10.2/filters/HagDemFilter.cpp)
- PDAL erkennt archiviertes HAG in LAS 1.4 direkt über den Extra-Bytes-VLR.
  Bei LAS 1.2 setzt der Reader `use_eb_vlr: true`. Damit verwendet er
  die Feldreihenfolge des VLR auch bei zusätzlichen Originalattributen.
  Eine explizite Reader-Liste in `extra_dims` ersetzt die Deskriptoren.
  Die Realdatenprüfung startet mit `tools/check-hag-dem.py --las-extra-bytes`.
  [PDAL LAS-Reader](https://pdal.io/en/stable/stages/readers.las.html#options) ·
  [HAG-Abnahme](../tools/check-hag-dem.py)
- `tools/check-hag-dem.py <pdal> --lv95-wkt` prüft das von PDAL erzeugte
  LV95-WKT mit LAS 1.4 im Punktformat 8 und dem amtlichen Solothurner
  DTM. PDAL liest `Confidence` und den exportierten Float64-HAG-Wert mit
  den Standardeinstellungen zurück. [HAG-Abnahme](../tools/check-hag-dem.py)
- Das Gegenstück zu `writers.dtm` ist die PDAL-Stagefolge
  `filters.delaunay`, `filters.faceraster`, `writers.raster`.
  Kozyklische Stützpunkte können verschiedene Delaunay-Diagonalen und daher
  verschiedene interpolierte Höhen ergeben. Java führt die XY-Geometrie
  lokal auf Basis der LAS-Rohkoordinaten. PDAL trianguliert die skalierten
  Weltkoordinaten. Für doppelte XY dokumentiert Java die Auswahl in
  Dateireihenfolge. `support_filename` ist eine Java-Writeroption. Der
  Referenzlauf verwendet die PDAL-NoData-Maske zur Prüfung der TIN-Abdeckung.
  [TIN-Realdatenabnahme](../tools/check-dtm.py)
- Der GeoTIFF-Writer heisst in PointCloud Java `writers.raster`. Für den
  PDAL-Referenzlauf setzt das Abnahmeskript den Typ auf `writers.gdal`.
  Deflate entspricht beim Referenzlauf `gdalopts: "COMPRESS=DEFLATE"`.
  Gemeinsame Pipelines setzen `output_type` und `binmode` explizit.
  [Rasterabnahme](../tools/check-ground-grid.py)
- PointCloud Java akzeptiert in `filters.expression` die Literale `+2.1e1`
  und `.5`. PDAL 2.10.2 weist diese Schreibweisen zurück. Verwende `2.1e1`
  und `0.5` für Pipelines, die mit beiden Engines laufen sollen.
- Beim Format-8-Fixture schreibt PointCloud Java die ursprünglichen 40 Bytes
  pro Punkt unverändert. PDAL 2.10.2 schreibt mit `extra_dims: "all"` 42 Bytes
  pro Punkt, weil es `Infrared` zusätzlich zum NIR-Standardfeld als Extra
  Bytes ablegt. [Fixture-Erzeugung](provenance.md#kleine-fixtures)
- `count: "Classification"` greift wie bei PDAL nur, wenn
  `Classification` in `dimensions` steht. Java gibt Klassenschlüssel als
  ganze Zahlen im JSON-Objekt `bins` aus. PDAL 2.10.2 verwendet
  Dezimaldarstellung wie `"2.000000"` und bietet zusätzlich `counts`.
  [PDAL-Statistikausgabe](https://github.com/PDAL/PDAL/blob/2.10.2/filters/StatsFilter.cpp#L1080-L1133)
- Die Realdatenabnahme vergleicht die vier mitgelieferten Pipelines und eine
  zusätzliche Pipeline für die 2014-Kachel mit PDAL im Streaming-Modus
  (`--stream`). Für Polygon-Ground-Crop prüft sie zusätzlich bytegleiche
  LAS- und JSON-Ausgaben mit einem und vier Java-Workern.
  [Referenzprüfung](../tools/check-real-data.py)
- Die Abnahme des Parallelpfads vergleicht Solothurn 2014 und Autzen
  in Dateireihenfolge mit seriellem Java und PDAL `readers.las`.
  Für berechnete LAS-1.4-Ausgabegrenzen toleriert dieser Vergleich
  höchstens eine Gleitkommaeinheit (ULP) Unterschied zu PDAL.
  Rohrecords, Quantisierung und Java-Ausgaben werden exakt geprüft.
  [Parallelvergleich](../tools/check-parallel-data.py)

[ASPRS LAS-Spezifikation](https://github.com/ASPRSorg/LAS) ·
[Herkunft und Fixtures](provenance.md)
