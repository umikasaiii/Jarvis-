# File Studio dentro JARVIS Android

**Decisione, 5 dicembre 2026:** File Studio non è più un progetto separato. È un modulo Android offline incluso nel completamento finale di JARVIS, anche a Core PC spento. Non è un requisito della Beta attuale. Stato: **approvato come perimetro, da implementare e collaudare**.

## Collocazione nella roadmap

- **E01/E03:** strumenti file e interfaccia unica dentro JARVIS. Riutilizzare il selettore file Android e il flusso di importazione esistente, senza mantenere un secondo archivio dei documenti.
- **A04/F:** riutilizzare Document RAG solo per i file importati su scelta esplicita, e applicare i criteri di protezione, integrità e recupero dei dati esistenti.
- **E04:** includere il collaudo di File Studio nei criteri di accettazione finale Android. Questa estensione non aggiunge una categoria o un macro-step ai 50 esistenti e non blocca il collaudo della Beta.

## Sviluppo e criteri di chiusura

1. Aprire ed esportare file selezionati localmente; non sovrascrivere l'originale senza conferma esplicita.
2. PDF: separare, unire, riordinare e modificare pagine. Definire e verificare la matrice delle conversioni supportate.
3. Archivi: verificare apertura, estrazione e compressione ZIP, 7z e RAR. Non considerare la creazione RAR consegnata se manca una libreria compatibile con Android e con la licenza del progetto; documentare il limite e concordare l'alternativa prima di chiudere quella voce.
4. Test automatici con file finti, errori comprensibili per formati non supportati, annullamento senza modificare gli originali e verifica di esportazione. Collaudo finale in modalità aereo su un'installazione isolata.
