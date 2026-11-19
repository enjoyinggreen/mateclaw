ALTER TABLE mate_wiki_chunk ADD COLUMN embedding_identity VARCHAR(64);
ALTER TABLE mate_wiki_chunk ADD COLUMN embedding_dimensions INTEGER;
ALTER TABLE mate_wiki_chunk ADD COLUMN embedding_source_hash VARCHAR(64);

ALTER TABLE mate_wiki_page ADD COLUMN embedding_identity VARCHAR(64);
ALTER TABLE mate_wiki_page ADD COLUMN embedding_dimensions INTEGER;
ALTER TABLE mate_wiki_page ADD COLUMN embedding_source_hash VARCHAR(64);
