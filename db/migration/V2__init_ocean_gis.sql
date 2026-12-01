CREATE SCHEMA IF NOT EXISTS ocean_gis;
CREATE EXTENSION IF NOT EXISTS postgis WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS btree_gist WITH SCHEMA public;

-- =========================================================
-- GIS 数据集
-- =========================================================

CREATE TABLE ocean_gis.gis_data_set (
    id              BIGINT       PRIMARY KEY,
    data_set_name   VARCHAR(100) NOT NULL,
    category_id     BIGINT       NOT NULL,
    data_set_code   VARCHAR(64)  NOT NULL,
    description     VARCHAR(500),
    file_count      INTEGER      NOT NULL DEFAULT 0,
    total_size_bytes BIGINT      NOT NULL DEFAULT 0,
    create_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted         INTEGER      NOT NULL DEFAULT 0,
    CONSTRAINT ck_gis_data_set_category
        CHECK (category_id BETWEEN 0 AND 2),
    CONSTRAINT ck_gis_data_set_file_count
        CHECK (file_count >= 0),
    CONSTRAINT ck_gis_data_set_total_size
        CHECK (total_size_bytes >= 0),
    CONSTRAINT ck_gis_data_set_deleted
        CHECK (deleted IN (0, 1)),
    CONSTRAINT uk_gis_data_set_code
        UNIQUE (data_set_code)
);

COMMENT ON TABLE ocean_gis.gis_data_set IS 'GIS 数据集';
COMMENT ON COLUMN ocean_gis.gis_data_set.total_size_bytes IS '未删除且源状态为 READY 的管理文件总大小（字节），包含工作区引用与配套文件，与元数据提取状态无关';
COMMENT ON COLUMN ocean_gis.gis_data_set.category_id IS '数据类别：0-影像数据，1-地形数据，2-矢量数据';
COMMENT ON COLUMN ocean_gis.gis_data_set.deleted IS '保留的框架删除标记；管理接口执行物理删除';

CREATE UNIQUE INDEX uk_gis_data_set_active_name
    ON ocean_gis.gis_data_set (data_set_name)
    WHERE deleted = 0;

CREATE INDEX idx_gis_data_set_category
    ON ocean_gis.gis_data_set (category_id)
    WHERE deleted = 0;

CREATE INDEX idx_gis_data_set_create_time
    ON ocean_gis.gis_data_set (create_time DESC)
    WHERE deleted = 0;


-- =========================================================
-- 数据集默认矢量样式快照及分类树
-- =========================================================

CREATE TABLE ocean_gis.gis_vector_dataset_style (
    id BIGINT PRIMARY KEY,
    data_set_id BIGINT NOT NULL UNIQUE REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    template_id VARCHAR(100) NOT NULL,
    template_version INTEGER NOT NULL CHECK (template_version > 0),
    schema_version INTEGER NOT NULL CHECK (schema_version > 0),
    definition JSONB NOT NULL CHECK (definition->>'kind' = 'VECTOR_DATASET_STYLE_TEMPLATE' AND (definition->>'schemaVersion')::integer = schema_version),
    cartography JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(cartography)='object'),
    template_checksum VARCHAR(64) NOT NULL,
    style_version BIGINT NOT NULL DEFAULT 1 CHECK (style_version > 0),
    data_revision BIGINT NOT NULL DEFAULT 0 CHECK (data_revision >= 0),
    display_revision BIGINT NOT NULL DEFAULT 0 CHECK (display_revision >= 0),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (data_set_id,id)
);
COMMENT ON TABLE ocean_gis.gis_vector_dataset_style IS '创建数据集时复制的不可变模板；数据和显示修订号独立更新，不随后台模板文件变化';

CREATE TABLE ocean_gis.gis_vector_group (
    id BIGINT PRIMARY KEY,
    data_set_id BIGINT NOT NULL,
    dataset_style_id BIGINT NOT NULL,
    parent_id BIGINT,
    group_key VARCHAR(100) NOT NULL,
    group_name VARCHAR(100) NOT NULL,
    node_type VARCHAR(32) NOT NULL CHECK (node_type IN ('GEOMETRY_FOLDER','BUSINESS_FOLDER','CLASSIFICATION','UNKNOWN_FOLDER','UNKNOWN_CLASSIFICATION')),
    geometry_type VARCHAR(10) CHECK (geometry_type IN ('POINT','LINE','POLYGON')),
    assignable BOOLEAN NOT NULL,
    default_style_key VARCHAR(100),
    enabled BOOLEAN NOT NULL DEFAULT true,
    sort_order INTEGER NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (data_set_id,id),
    UNIQUE (data_set_id,group_key),
    FOREIGN KEY (data_set_id,dataset_style_id) REFERENCES ocean_gis.gis_vector_dataset_style(data_set_id,id) ON DELETE CASCADE,
    FOREIGN KEY (data_set_id,parent_id) REFERENCES ocean_gis.gis_vector_group(data_set_id,id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    CHECK (assignable = (node_type IN ('CLASSIFICATION','UNKNOWN_CLASSIFICATION'))),
    CHECK (NOT assignable OR (geometry_type IS NOT NULL AND default_style_key IS NOT NULL))
);
CREATE INDEX idx_gis_vector_group_parent ON ocean_gis.gis_vector_group(data_set_id,parent_id,sort_order);
COMMENT ON COLUMN ocean_gis.gis_vector_group.default_style_key IS '数据集不可变快照中styles的业务键；初始化时校验引用完整性与几何类别';

-- =========================================================
-- GIS 原始文件上传、下载传输记录
-- =========================================================

-- =========================================================
-- GIS 文件元数据
-- =========================================================

CREATE TABLE ocean_gis.gis_file_group (
    id BIGINT PRIMARY KEY,
    data_set_id BIGINT NOT NULL REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    name VARCHAR(255) NOT NULL,
    format VARCHAR(32) NOT NULL,
    entry_file_id BIGINT,
    assembly_status VARCHAR(24) NOT NULL DEFAULT 'INCOMPLETE'
        CHECK (assembly_status IN ('COMPLETE','INCOMPLETE','UNKNOWN','BLOCKED','DUPLICATE')),
    parse_status VARCHAR(24) NOT NULL DEFAULT 'PARKED'
        CHECK (parse_status IN ('PARKED','QUEUED','RUNNING','COMPLETED','FAILED','NOT_APPLICABLE','REIMPORT_REQUIRED')),
    input_revision BIGINT NOT NULL DEFAULT 0 CHECK (input_revision >= 0),
    fingerprint VARCHAR(64) CHECK (fingerprint ~ '^[a-f0-9]{64}$'),
    duplicate_of_group_id BIGINT,
    matched_revision BIGINT CHECK (matched_revision >= 0),
    read_options_json TEXT NOT NULL DEFAULT '{}',
    error_code VARCHAR(64),
    error_message VARCHAR(1000),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0,1)),
    UNIQUE (data_set_id,id),
    CONSTRAINT ck_gis_file_group_duplicate CHECK (
        (assembly_status='DUPLICATE') = (duplicate_of_group_id IS NOT NULL AND matched_revision IS NOT NULL)
        AND (assembly_status<>'DUPLICATE' OR fingerprint IS NULL)),
    CONSTRAINT ck_gis_file_group_queued CHECK (
        parse_status NOT IN ('QUEUED','RUNNING') OR (assembly_status='COMPLETE' AND entry_file_id IS NOT NULL)),
    CONSTRAINT ck_gis_file_group_not_self_duplicate CHECK (duplicate_of_group_id IS NULL OR duplicate_of_group_id<>id),
    CONSTRAINT fk_gis_file_group_duplicate FOREIGN KEY (data_set_id,duplicate_of_group_id)
        REFERENCES ocean_gis.gis_file_group(data_set_id,id) DEFERRABLE INITIALLY DEFERRED
);
CREATE UNIQUE INDEX uk_gis_file_group_fingerprint ON ocean_gis.gis_file_group(data_set_id,fingerprint)
    WHERE deleted=0 AND fingerprint IS NOT NULL;
CREATE INDEX idx_gis_file_group_data_set ON ocean_gis.gis_file_group(data_set_id,create_time DESC) WHERE deleted=0;
CREATE INDEX idx_gis_file_group_duplicate ON ocean_gis.gis_file_group(duplicate_of_group_id) WHERE duplicate_of_group_id IS NOT NULL;
COMMENT ON TABLE ocean_gis.gis_file_group IS '文件组逻辑数据源；独立于矢量业务分类树，每个物理成员只属于一个组';
COMMENT ON COLUMN ocean_gis.gis_file_group.fingerprint IS '完整规范化成员清单及SHA256指纹；不包含路径、批次及读取参数';
COMMENT ON COLUMN ocean_gis.gis_file_group.input_revision IS '仅有效成员或读取参数变化时递增，解析提交必须核对';
COMMENT ON COLUMN ocean_gis.gis_file_group.duplicate_of_group_id IS '重复输入匹配的规范组ID快照；源文件保留在本组，不迁移或自动删除';
COMMENT ON COLUMN ocean_gis.gis_file_group.matched_revision IS '重复匹配时规范组的输入修订快照';

CREATE TABLE ocean_gis.gis_file_meta (
    id                       BIGINT        PRIMARY KEY,
    data_set_id              BIGINT        NOT NULL,
    file_group_id            BIGINT,
    member_path              VARCHAR(1000),
    ingest_outcome           VARCHAR(32) CHECK (ingest_outcome IN ('REGISTERED','DUPLICATE')),
    vector_placement         VARCHAR(10) CHECK (vector_placement IN ('AUTO','UNKNOWN','X_LIGHT')),
    vector_dataset_style_id  BIGINT,
    original_name            VARCHAR(255)  NOT NULL,
    source_type              VARCHAR(20) NOT NULL DEFAULT 'UPLOAD' CHECK (source_type IN ('UPLOAD', 'WORKSPACE')),
    workspace_code           VARCHAR(64),
    relative_path            VARCHAR(1000),
    source_modified_at       BIGINT,
    ingest_progress_id       VARCHAR(128),
    ingest_file_index        INTEGER CHECK (ingest_file_index >= 0),
    storage_name             VARCHAR(255),
    storage_key              VARCHAR(1000),
    storage_type             VARCHAR(20),
    extension                VARCHAR(32),
    size_bytes               BIGINT        NOT NULL DEFAULT 0,
    sha256                   VARCHAR(64),
    created_by              BIGINT,
    file_status            VARCHAR(20)   NOT NULL DEFAULT 'PENDING',
    raw_retention          VARCHAR(20)   NOT NULL DEFAULT 'RETAINED' CHECK (raw_retention IN ('RETAINED','RELEASE_PENDING','RELEASED')),
    cleanup_status           VARCHAR(20)   NOT NULL DEFAULT 'NOT_REQUIRED',
    error_message            VARCHAR(1000),
    metadata_status          VARCHAR(24)   NOT NULL DEFAULT 'QUEUED',
    metadata_version         BIGINT        NOT NULL DEFAULT 0,
    metadata_lease_expires_at TIMESTAMP,
    metadata_error_code      VARCHAR(64),
    metadata_error_message   VARCHAR(1000),
    metadata_extracted_at    TIMESTAMP,
    representative_longitude DOUBLE PRECISION,
    representative_latitude  DOUBLE PRECISION,
    representative_layer_key VARCHAR(255),
    representative_extent_kind VARCHAR(32),
    create_time              TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time              TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted                  INTEGER       NOT NULL DEFAULT 0,
    CONSTRAINT ck_gis_file_meta_storage_type
        CHECK (storage_type IN ('LOCAL', 'MINIO', 'S3')),
    FOREIGN KEY (data_set_id) REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    CONSTRAINT fk_gis_file_meta_group FOREIGN KEY (data_set_id,file_group_id)
        REFERENCES ocean_gis.gis_file_group(data_set_id,id),
    CONSTRAINT ck_gis_file_meta_member CHECK (
        (file_group_id IS NULL AND member_path IS NULL)
        OR (file_group_id IS NOT NULL AND member_path IS NOT NULL AND member_path<>''
            AND member_path !~ '(^/|(^|/)\.\.(/|$)|:|\\)')),
    FOREIGN KEY (data_set_id,vector_dataset_style_id) REFERENCES ocean_gis.gis_vector_dataset_style(data_set_id,id) ON DELETE CASCADE,
    CONSTRAINT ck_gis_file_meta_metadata_status
        CHECK (metadata_status IN ('WAITING', 'PARKED', 'QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'NOT_APPLICABLE')),
    CONSTRAINT ck_gis_file_meta_metadata_version CHECK (metadata_version >= 0),
    CONSTRAINT ck_gis_file_meta_representative_point
        CHECK (
            (representative_longitude IS NULL AND representative_latitude IS NULL
             AND representative_layer_key IS NULL AND representative_extent_kind IS NULL)
            OR (representative_longitude IS NOT NULL AND representative_latitude IS NOT NULL
                AND representative_layer_key IS NOT NULL AND representative_extent_kind IS NOT NULL
                AND representative_longitude BETWEEN -180 AND 180
                AND representative_latitude BETWEEN -90 AND 90
                AND representative_layer_key <> ''
                AND representative_extent_kind IN ('RASTER_FOOTPRINT', 'VECTOR_ENVELOPE'))
        ),
    -- 合法空集合可完成提取而没有空间范围；已有代表点只能属于已完成的元数据。
    CONSTRAINT ck_gis_file_meta_completed_point
        CHECK (representative_longitude IS NULL OR metadata_status = 'COMPLETED'),
    CONSTRAINT ck_gis_file_meta_metadata_lease
        CHECK ((metadata_status IN ('RUNNING', 'WAITING'))
               = (metadata_lease_expires_at IS NOT NULL)),
    CONSTRAINT ck_gis_file_meta_size
        CHECK (size_bytes >= 0),
    CONSTRAINT ck_gis_file_meta_deleted
        CHECK (deleted IN (0, 1)),
    CONSTRAINT ck_gis_file_meta_file_status
        CHECK (file_status IN ('PENDING', 'READY', 'FAILED')),
    CONSTRAINT ck_gis_file_meta_cleanup_status
        CHECK (cleanup_status IN ('NOT_REQUIRED', 'PENDING', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_gis_file_meta_storage_required
        CHECK ((source_type = 'WORKSPACE'
                    AND workspace_code IS NOT NULL AND workspace_code ~ '^[A-Z0-9_.-]{1,64}$'
                    AND relative_path IS NOT NULL AND relative_path <> ''
                    AND relative_path !~ '(^/|(^|/)\.\.(/|$)|:|\\)'
                    AND source_modified_at IS NOT NULL
                    AND storage_name IS NULL AND storage_key IS NULL AND storage_type IS NULL
                    AND file_status = 'READY' AND cleanup_status = 'NOT_REQUIRED')
            OR (source_type = 'UPLOAD'
                    AND workspace_code IS NULL AND relative_path IS NULL AND source_modified_at IS NULL
                    AND storage_type IS NOT NULL
                    AND (file_status = 'FAILED' OR (storage_name IS NOT NULL AND storage_key IS NOT NULL)))),
    CONSTRAINT ck_gis_file_meta_cleanup_file_status
        CHECK (file_status = 'FAILED' OR cleanup_status = 'NOT_REQUIRED'),
    CONSTRAINT ck_gis_file_meta_cleanup_pending_key
        CHECK (
            cleanup_status NOT IN ('PENDING', 'FAILED')
            OR (file_status = 'FAILED' AND storage_key IS NOT NULL)
        ),
    CONSTRAINT ck_gis_file_meta_cleanup_completed
        CHECK (
            cleanup_status <> 'COMPLETED'
            OR (file_status = 'FAILED' AND storage_key IS NULL)
        )
);

ALTER TABLE ocean_gis.gis_file_meta ADD CONSTRAINT uk_gis_file_meta_group_identity UNIQUE (file_group_id,id);
ALTER TABLE ocean_gis.gis_file_group ADD CONSTRAINT fk_gis_file_group_entry
    FOREIGN KEY (id,entry_file_id) REFERENCES ocean_gis.gis_file_meta(file_group_id,id)
    DEFERRABLE INITIALLY DEFERRED;
CREATE UNIQUE INDEX uk_gis_file_meta_group_member ON ocean_gis.gis_file_meta(file_group_id,lower(member_path))
    WHERE deleted=0 AND file_group_id IS NOT NULL;
COMMENT ON COLUMN ocean_gis.gis_file_meta.file_group_id IS '物理文件唯一所属的逻辑组；无法可靠识别时为空';
COMMENT ON COLUMN ocean_gis.gis_file_meta.member_path IS '可靠来源的组内成员相对路径，不使用UUID存储名推测';
COMMENT ON COLUMN ocean_gis.gis_file_meta.ingest_outcome IS '本次接入结果，独立于文件组解析状态';

COMMENT ON TABLE ocean_gis.gis_file_meta IS 'GIS 文件元数据';
COMMENT ON COLUMN ocean_gis.gis_file_meta.source_type IS 'UPLOAD-上传托管文件；WORKSPACE-受控工作区原位引用，不产生接入传输记录';
COMMENT ON COLUMN ocean_gis.gis_file_meta.workspace_code IS '服务器配置的工作区编码，不保存服务器绝对路径';
COMMENT ON COLUMN ocean_gis.gis_file_meta.relative_path IS '工作区内规范化相对文件路径';
COMMENT ON COLUMN ocean_gis.gis_file_meta.source_modified_at IS '登记时源文件最后修改时间，Unix毫秒，与大小共同校验来源是否变化';
COMMENT ON COLUMN ocean_gis.gis_file_meta.file_status IS '源文件状态：PENDING、READY、FAILED；空间解析状态由metadata_status独立维护';
COMMENT ON COLUMN ocean_gis.gis_file_meta.created_by IS '文件登记人';
COMMENT ON COLUMN ocean_gis.gis_file_meta.storage_key IS '统一 GIS 存储根目录下的原始文件 Key：datasets/{dataSetId}/originals/{storageName}';
COMMENT ON COLUMN ocean_gis.gis_file_meta.storage_type IS '存储类型：LOCAL、MINIO 或 S3';
COMMENT ON COLUMN ocean_gis.gis_file_meta.cleanup_status IS '失败文件资源清理状态：NOT_REQUIRED、PENDING、COMPLETED、FAILED';
COMMENT ON COLUMN ocean_gis.gis_file_meta.representative_longitude IS '元数据完成且有空间范围时保存的文件代表点经度，EPSG:4326；空集合为NULL，分页直接读取';
COMMENT ON COLUMN ocean_gis.gis_file_meta.representative_latitude IS '元数据完成时保存的文件代表点纬度，EPSG:4326';
COMMENT ON COLUMN ocean_gis.gis_file_meta.representative_layer_key IS '代表点来源图层键；面按实际面积、线按实际长度选择主要分块';
COMMENT ON COLUMN ocean_gis.gis_file_meta.representative_extent_kind IS '代表点来源范围类型；VECTOR_ENVELOPE 不保证点位于真实矢量要素内';

COMMENT ON COLUMN ocean_gis.gis_file_meta.ingest_progress_id IS '仅关联执行期间的实时进度，接入结束后清空，不保存接入历史';
CREATE INDEX idx_gis_file_meta_ingest_progress ON ocean_gis.gis_file_meta (ingest_progress_id) WHERE ingest_progress_id IS NOT NULL;
CREATE UNIQUE INDEX uk_gis_file_meta_ingest_index ON ocean_gis.gis_file_meta (ingest_progress_id, ingest_file_index) WHERE ingest_progress_id IS NOT NULL AND ingest_file_index IS NOT NULL;

CREATE UNIQUE INDEX uk_gis_file_meta_active_storage
    ON ocean_gis.gis_file_meta (storage_type, storage_key)
    WHERE deleted = 0 AND source_type = 'UPLOAD';

CREATE UNIQUE INDEX uk_gis_file_meta_active_workspace
    ON ocean_gis.gis_file_meta (data_set_id, workspace_code, relative_path)
    WHERE deleted = 0 AND source_type = 'WORKSPACE';

CREATE INDEX idx_gis_file_meta_data_set
    ON ocean_gis.gis_file_meta (data_set_id, create_time DESC)
    WHERE deleted = 0;

CREATE INDEX idx_gis_file_meta_sha256
    ON ocean_gis.gis_file_meta (sha256)
    WHERE deleted = 0 AND sha256 IS NOT NULL;

CREATE INDEX idx_gis_file_meta_metadata_queue
    ON ocean_gis.gis_file_meta (metadata_status, metadata_lease_expires_at, create_time)
    WHERE deleted = 0 AND file_status = 'READY';

COMMENT ON COLUMN ocean_gis.gis_file_meta.metadata_status IS '元数据提取状态：WAITING等待本批收口；PARKED已接收但暂不能解析；QUEUED可领取，RUNNING解析中；COMPLETED后空间信息可检索';
COMMENT ON COLUMN ocean_gis.gis_file_meta.metadata_version IS '领取或重新提取时递增，阻止过期任务提交';
COMMENT ON COLUMN ocean_gis.gis_file_meta.metadata_lease_expires_at IS '解析执行或工作区扫描等待租约到期时间；扫描中断后等待文件转为失败';

CREATE TABLE ocean_gis.gis_raster_spatial_metadata (
    id                      BIGINT PRIMARY KEY,
    file_meta_id            BIGINT NOT NULL REFERENCES ocean_gis.gis_file_meta(id) ON DELETE CASCADE,
    file_group_id           BIGINT NOT NULL REFERENCES ocean_gis.gis_file_group(id) ON DELETE CASCADE,
    input_revision          BIGINT NOT NULL CHECK (input_revision > 0),
    layer_key               VARCHAR(255) NOT NULL,
    layer_name              VARCHAR(255),
    source_crs_code         VARCHAR(100),
    source_crs_wkt          TEXT,
    source_unit             VARCHAR(100),
    source_extent           JSONB NOT NULL,
    geographic_extent       public.geometry(Geometry,4326),
    extent_kind             VARCHAR(32) NOT NULL CHECK (extent_kind = 'RASTER_FOOTPRINT'),
    raster_width            INTEGER CHECK (raster_width > 0),
    raster_height           INTEGER CHECK (raster_height > 0),
    band_count              INTEGER CHECK (band_count > 0),
    resolution_x            DOUBLE PRECISION CHECK (resolution_x > 0 AND resolution_x < 'Infinity'::float8),
    resolution_y            DOUBLE PRECISION CHECK (resolution_y > 0 AND resolution_y < 'Infinity'::float8),
    resolution_unit         VARCHAR(100),
    tile_matrix_set_id      VARCHAR(100),
    tile_width              INTEGER CHECK (tile_width > 0),
    tile_height             INTEGER CHECK (tile_height > 0),
    recommended_max_zoom    INTEGER CHECK (recommended_max_zoom BETWEEN 0 AND 22),
    calculation_details     JSONB NOT NULL DEFAULT '{}'::jsonb,
    extra_metadata          JSONB NOT NULL DEFAULT '{}'::jsonb,
    CONSTRAINT uk_gis_raster_spatial_metadata_layer UNIQUE (file_group_id, input_revision, layer_key),
    CONSTRAINT ck_gis_raster_spatial_metadata_geometry
        CHECK (geographic_extent IS NULL OR (NOT public.ST_IsEmpty(geographic_extent) AND public.ST_IsValid(geographic_extent))),
    CONSTRAINT ck_gis_raster_spatial_metadata_zoom
        CHECK (recommended_max_zoom IS NULL OR (tile_matrix_set_id IS NOT NULL AND tile_width IS NOT NULL AND tile_height IS NOT NULL))
);

CREATE INDEX idx_gis_raster_spatial_metadata_file ON ocean_gis.gis_raster_spatial_metadata (file_meta_id);
CREATE INDEX idx_gis_raster_spatial_metadata_extent ON ocean_gis.gis_raster_spatial_metadata USING GIST (geographic_extent);
CREATE INDEX idx_gis_raster_spatial_metadata_zoom ON ocean_gis.gis_raster_spatial_metadata (tile_matrix_set_id, recommended_max_zoom);
COMMENT ON TABLE ocean_gis.gis_raster_spatial_metadata IS '当前文件组修订的栅格集合空间信息与推荐层级';
COMMENT ON COLUMN ocean_gis.gis_raster_spatial_metadata.geographic_extent IS 'EPSG:4326 经度/纬度范围';
COMMENT ON COLUMN ocean_gis.gis_raster_spatial_metadata.recommended_max_zoom IS '按源分辨率估算的推荐层级，不代表成果实际层级';

-- =========================================================
-- GIS 文件操作逐文件明细
-- =========================================================

CREATE TABLE ocean_gis.gis_ingestion_batch (
    id VARCHAR(120) PRIMARY KEY,
    data_set_id BIGINT NOT NULL REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    category_id BIGINT NOT NULL,
    type VARCHAR(32) NOT NULL CHECK (type IN ('GIS_UPLOAD','GIS_WORKSPACE_IMPORT')),
    title VARCHAR(300) NOT NULL,
    operator_id BIGINT,
    workspace_request TEXT,
    scan_token VARCHAR(36),
    scan_lease_until TIMESTAMP,
    input_error VARCHAR(1000),
    skipped_count INTEGER NOT NULL DEFAULT 0 CHECK (skipped_count >= 0),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    sealed_at TIMESTAMP
);
CREATE INDEX idx_gis_ingestion_batch_workspace ON ocean_gis.gis_ingestion_batch(create_time)
    WHERE workspace_request IS NOT NULL AND sealed_at IS NULL;
COMMENT ON TABLE ocean_gis.gis_ingestion_batch IS '数据接入来源及封存状态，执行结果以文件组任务汇总';

CREATE TABLE ocean_gis.gis_ingestion_job (
    id BIGINT PRIMARY KEY,
    batch_id VARCHAR(120) NOT NULL REFERENCES ocean_gis.gis_ingestion_batch(id) ON DELETE CASCADE,
    category_id BIGINT NOT NULL,
    group_key VARCHAR(64) NOT NULL,
    group_name VARCHAR(255) NOT NULL,
    member_manifest TEXT NOT NULL,
    registered_files TEXT,
    file_group_id BIGINT REFERENCES ocean_gis.gis_file_group(id) ON DELETE SET NULL,
    input_revision BIGINT CHECK (input_revision IS NULL OR input_revision >= 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('QUEUED','RUNNING','COMPLETED','SKIPPED','FAILED')),
    stage VARCHAR(48) NOT NULL,
    error_message VARCHAR(1000),
    claim_version BIGINT NOT NULL DEFAULT 0 CHECK (claim_version >= 0),
    available_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_expires_at TIMESTAMP,
    UNIQUE (batch_id,group_key),
    CHECK ((status='RUNNING') = (lease_expires_at IS NOT NULL))
);
CREATE INDEX idx_gis_ingestion_job_dispatch ON ocean_gis.gis_ingestion_job(category_id,id)
    WHERE status IN ('QUEUED','RUNNING');
CREATE INDEX idx_gis_ingestion_job_group ON ocean_gis.gis_ingestion_job(file_group_id,input_revision)
    WHERE file_group_id IS NOT NULL AND status IN ('QUEUED','RUNNING');
COMMENT ON TABLE ocean_gis.gis_ingestion_job IS '文件组确定输入、执行租约及最后一次持久化阶段';

-- 原始快照、工作包与发布快照分别拥有独立的存储生命周期。
CREATE TABLE ocean_gis.gis_vector_resource (
    id BIGINT PRIMARY KEY,
    data_set_id BIGINT REFERENCES ocean_gis.gis_data_set(id) ON DELETE SET NULL,
    source_file_id BIGINT REFERENCES ocean_gis.gis_file_meta(id) ON DELETE SET NULL,
    file_group_id BIGINT REFERENCES ocean_gis.gis_file_group(id) ON DELETE SET NULL,
    input_revision BIGINT CHECK (input_revision > 0),
    resource_kind VARCHAR(20) NOT NULL CHECK (resource_kind IN ('SOURCE','WORKING','PUBLICATION')),
    storage_type VARCHAR(20) NOT NULL CHECK (storage_type IN ('GPKG','POSTGIS')),
    storage_key VARCHAR(200),
    status VARCHAR(20) NOT NULL CHECK (status IN ('READY','RETIRED')),
    data_version BIGINT NOT NULL DEFAULT 1,
    size_bytes BIGINT NOT NULL DEFAULT 0 CHECK (size_bytes >= 0),
    checksum VARCHAR(64),
    definition JSONB NOT NULL DEFAULT '{}'::jsonb,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (status='RETIRED' OR storage_type = 'POSTGIS' OR
        (storage_key IS NOT NULL AND (resource_kind='WORKING' OR checksum IS NOT NULL)))
);
CREATE UNIQUE INDEX uk_vector_source_snapshot ON ocean_gis.gis_vector_resource(file_group_id,input_revision)
    WHERE resource_kind='SOURCE' AND status='READY';
CREATE INDEX idx_vector_resource_dataset ON ocean_gis.gis_vector_resource(data_set_id,resource_kind,status);

-- 变更记录同时承载工作包写入意图和瓦片失效范围，写入失败后可幂等恢复。
CREATE TABLE ocean_gis.gis_vector_change (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    data_set_id BIGINT NOT NULL REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    resource_id BIGINT REFERENCES ocean_gis.gis_vector_resource(id),
    request JSONB,
    applied BOOLEAN NOT NULL DEFAULT true,
    bounds public.geometry(Geometry,3857),
    global_change BOOLEAN NOT NULL DEFAULT false,
    transaction_id BIGINT NOT NULL DEFAULT txid_current(),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (applied OR (resource_id IS NOT NULL AND request IS NOT NULL))
);
CREATE INDEX idx_vector_change_dataset ON ocean_gis.gis_vector_change(data_set_id,id);
CREATE INDEX idx_vector_change_bounds ON ocean_gis.gis_vector_change USING GIST(data_set_id,bounds);
CREATE INDEX idx_vector_change_pending ON ocean_gis.gis_vector_change(data_set_id,id) WHERE NOT applied;
COMMENT ON TABLE ocean_gis.gis_vector_change IS '持久化矢量变更；空间范围覆盖修改前后几何，缓存按局部修订号读取';

CREATE FUNCTION ocean_gis.record_vector_dataset_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.data_revision <> OLD.data_revision AND NOT EXISTS (
        SELECT 1 FROM ocean_gis.gis_vector_change
        WHERE data_set_id=NEW.data_set_id AND transaction_id=txid_current()
    ) THEN
        INSERT INTO ocean_gis.gis_vector_change(data_set_id,global_change) VALUES(NEW.data_set_id,true);
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_vector_dataset_change AFTER UPDATE OF data_revision
    ON ocean_gis.gis_vector_dataset_style FOR EACH ROW EXECUTE FUNCTION ocean_gis.record_vector_dataset_change();

CREATE TABLE ocean_gis.gis_vector_source_layer (
    id BIGINT PRIMARY KEY,
    file_group_id BIGINT REFERENCES ocean_gis.gis_file_group(id) ON DELETE SET NULL,
    input_revision BIGINT NOT NULL CHECK (input_revision > 0),
    resource_id BIGINT REFERENCES ocean_gis.gis_vector_resource(id),
    layer_key VARCHAR(255) NOT NULL,
    layer_name TEXT NOT NULL,
    table_name VARCHAR(100),
    feature_count BIGINT CHECK (feature_count >= 0),
    source_crs TEXT,
    source_extent JSONB,
    geographic_extent public.geometry(Geometry,4326),
    schema_definition JSONB NOT NULL,
    UNIQUE(file_group_id,input_revision,layer_key),
    CHECK ((resource_id IS NULL) = (table_name IS NULL)),
    CHECK (geographic_extent IS NULL OR
        (NOT public.ST_IsEmpty(geographic_extent) AND public.ST_IsValid(geographic_extent)))
);
CREATE INDEX idx_gis_vector_source_layer_extent
ON ocean_gis.gis_vector_source_layer USING GIST (geographic_extent);

CREATE TABLE ocean_gis.gis_vector_style_scheme (
    id BIGINT PRIMARY KEY,
    data_set_id BIGINT NOT NULL REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    name VARCHAR(100) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    definition JSONB NOT NULL CHECK (jsonb_typeof(definition)='object'),
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(data_set_id,name)
);

CREATE TABLE ocean_gis.gis_vector_layer (
    id BIGINT PRIMARY KEY,
    data_set_id BIGINT NOT NULL REFERENCES ocean_gis.gis_data_set(id) ON DELETE CASCADE,
    source_file_id BIGINT REFERENCES ocean_gis.gis_file_meta(id),
    resource_id BIGINT REFERENCES ocean_gis.gis_vector_resource(id),
    source_layer_id BIGINT REFERENCES ocean_gis.gis_vector_source_layer(id),
    group_id BIGINT NOT NULL,
    original_group_id BIGINT NOT NULL,
    geometry_type VARCHAR(10) NOT NULL CHECK (geometry_type IN ('POINT','LINE','POLYGON')),
    assignment_mode VARCHAR(10) NOT NULL DEFAULT 'AUTO' CHECK (assignment_mode IN ('AUTO','MANUAL')),
    enabled BOOLEAN NOT NULL DEFAULT false,
    style_mode VARCHAR(32) NOT NULL CHECK (style_mode IN ('UNCONFIGURED','INHERIT_TARGET_GROUP','CUSTOM')),
    presentation_version BIGINT NOT NULL DEFAULT 1 CHECK (presentation_version > 0),
    layer_key VARCHAR(255) NOT NULL,
    layer_name VARCHAR(100) NOT NULL,
    layer_status VARCHAR(20) NOT NULL DEFAULT 'IMPORTING'
        CHECK (layer_status IN ('IMPORTING','READY','FAILED')),
    feature_count BIGINT NOT NULL DEFAULT 0 CHECK (feature_count >= 0),
    geographic_extent public.geometry(Geometry,4326),
    geometry_types JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(geometry_types) = 'array'),
    data_version BIGINT NOT NULL DEFAULT 0 CHECK (data_version >= 0),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0,1)),
    UNIQUE (source_file_id, layer_key),
    FOREIGN KEY (data_set_id,group_id) REFERENCES ocean_gis.gis_vector_group(data_set_id,id) ON DELETE CASCADE,
    FOREIGN KEY (data_set_id,original_group_id) REFERENCES ocean_gis.gis_vector_group(data_set_id,id) ON DELETE CASCADE,
    CHECK (style_mode != 'UNCONFIGURED' OR NOT enabled),
    CHECK (deleted = 1 OR source_file_id IS NOT NULL),
    CHECK (geographic_extent IS NULL OR
        (NOT public.ST_IsEmpty(geographic_extent) AND public.ST_IsValid(geographic_extent)))
);
CREATE INDEX idx_gis_vector_layer_dataset ON ocean_gis.gis_vector_layer(data_set_id, id) WHERE deleted = 0;
CREATE INDEX idx_gis_vector_layer_source ON ocean_gis.gis_vector_layer(source_file_id) WHERE deleted = 0;
CREATE INDEX idx_gis_vector_layer_group ON ocean_gis.gis_vector_layer(data_set_id,group_id,id) WHERE deleted=0;

CREATE TABLE ocean_gis.gis_vector_feature (
    id BIGINT PRIMARY KEY,
    layer_id BIGINT NOT NULL REFERENCES ocean_gis.gis_vector_layer(id) ON DELETE CASCADE,
    source_layer_id BIGINT REFERENCES ocean_gis.gis_vector_source_layer(id),
    geom public.geometry NOT NULL,
    display_geom public.geometry(Geometry,3857) GENERATED ALWAYS AS (
        public.ST_Transform(public.ST_Force2D(CASE
            WHEN geom OPERATOR(public.@) public.ST_MakeEnvelope(-180,-85.0511287798066,180,85.0511287798066,4326) THEN geom
            ELSE public.ST_Intersection(geom,public.ST_MakeEnvelope(-180,-85.0511287798066,180,85.0511287798066,4326))
        END),3857)
    ) STORED,
    properties JSONB,
    source_feature_id JSONB,
    source_feature_index BIGINT CHECK (source_feature_index >= 0),
    source_geometry_path VARCHAR(512),
    classification_rule_key VARCHAR(100),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0,1)),
    UNIQUE (layer_id, source_layer_id, source_feature_index, source_geometry_path),
    CHECK ((source_feature_index IS NULL AND source_geometry_path IS NULL)
        OR (source_feature_index IS NOT NULL AND source_geometry_path IS NOT NULL AND source_geometry_path LIKE '/geometry%')),
    CHECK (public.ST_SRID(geom) = 4326 AND public.ST_NDims(geom) IN (2,3)
        AND NOT public.ST_IsEmpty(geom) AND public.ST_IsValid(geom)),
    CHECK (properties IS NULL OR jsonb_typeof(properties) IN ('object','null')),
    CHECK (source_feature_id IS NULL OR jsonb_typeof(source_feature_id) IN ('string','number'))
);
CREATE INDEX idx_gis_vector_feature_layer ON ocean_gis.gis_vector_feature(layer_id, id) WHERE deleted = 0;
CREATE INDEX idx_gis_vector_feature_geom ON ocean_gis.gis_vector_feature USING GIST(geom) WHERE deleted = 0;
CREATE INDEX idx_gis_vector_feature_display ON ocean_gis.gis_vector_feature USING GIST(layer_id,display_geom) WHERE deleted = 0;
COMMENT ON TABLE ocean_gis.gis_vector_layer IS '从原始矢量文件提取的可编辑图层；同一来源文件允许生成多个图层';
COMMENT ON COLUMN ocean_gis.gis_vector_layer.layer_key IS '来源文件、初始分类及几何类别组成的稳定键；手动移组不变更';
COMMENT ON COLUMN ocean_gis.gis_vector_layer.geographic_extent IS '当前要素的二维包围范围；与来源文件范围独立维护';
COMMENT ON TABLE ocean_gis.gis_vector_feature IS '逐要素几何与属性；编辑不回写来源文件';
COMMENT ON COLUMN ocean_gis.gis_vector_feature.geom IS 'SRID 4326，保留 XY 或 XYZ；空间索引和默认空间查询为二维';
COMMENT ON COLUMN ocean_gis.gis_vector_feature.display_geom IS '从原始几何自动生成的二维Web Mercator显示缓存；编辑及导入自动同步，不参与业务属性和原始几何编辑';
COMMENT ON COLUMN ocean_gis.gis_vector_feature.source_feature_index IS '来源文件内从零开始的要素序号；交互新增的要素为空';

CREATE TABLE ocean_gis.gis_vector_style (
    id BIGINT PRIMARY KEY,
    layer_id BIGINT REFERENCES ocean_gis.gis_vector_layer(id) ON DELETE CASCADE,
    scope VARCHAR(10) NOT NULL DEFAULT 'LAYER',
    group_id BIGINT REFERENCES ocean_gis.gis_vector_group(id) ON DELETE CASCADE,
    feature_id BIGINT REFERENCES ocean_gis.gis_vector_feature(id) ON DELETE CASCADE,
    CONSTRAINT ck_vector_style_scope CHECK (
        (scope='LAYER' AND layer_id IS NOT NULL AND group_id IS NULL AND feature_id IS NULL) OR
        (scope='GROUP' AND group_id IS NOT NULL AND layer_id IS NULL AND feature_id IS NULL AND NOT is_default) OR
        (scope='FEATURE' AND feature_id IS NOT NULL AND layer_id IS NULL AND group_id IS NULL AND NOT is_default)),
    UNIQUE(group_id), UNIQUE(feature_id),
    name VARCHAR(100) NOT NULL CHECK (btrim(name) <> ''),
    is_default BOOLEAN NOT NULL DEFAULT false,
    definition JSONB NOT NULL,
    version BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (layer_id, name),
    CHECK (jsonb_typeof(definition) = 'object'
        AND definition @> '{"schemaVersion":1}'::jsonb
        AND ((scope='LAYER' AND definition ? 'rules' AND jsonb_typeof(definition->'rules')='array')
            OR (scope IN ('GROUP','FEATURE') AND definition ? 'symbol' AND jsonb_typeof(definition->'symbol')='object')))
);
CREATE UNIQUE INDEX uk_gis_vector_style_default ON ocean_gis.gis_vector_style(layer_id) WHERE is_default;
COMMENT ON TABLE ocean_gis.gis_vector_style IS '图层样式方案及有序渲染规则，样式版本与要素数据版本独立';
COMMENT ON COLUMN ocean_gis.gis_vector_style.definition IS 'schemaVersion=1；rules 按几何类别、属性及连续 zoom 匹配，首条命中生效';
COMMENT ON COLUMN ocean_gis.gis_vector_style.is_default IS '同一图层至多一个默认方案，业务层保证默认方案不被删除';

-- 显示查询中的参数化条件解释器；不拼接或执行模板提供的SQL。
CREATE FUNCTION ocean_gis.vector_rule_value(v JSONB, field_name TEXT) RETURNS JSONB
LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS $$
DECLARE t TEXT;
BEGIN
    IF v IS NULL OR v='null'::jsonb THEN RETURN NULL; END IF;
    IF jsonb_typeof(v)='string' THEN
        t:=btrim(v #>> '{}', E' \t\r\n');
        IF t='' THEN RETURN NULL; END IF;
    END IF;
    IF field_name='fclass' THEN
        IF jsonb_typeof(v)!='string' THEN RETURN NULL; END IF;
        RETURN to_jsonb(lower(t));
    ELSIF field_name='id' THEN
        IF jsonb_typeof(v)='string' THEN RETURN to_jsonb(t); END IF;
        IF jsonb_typeof(v)='number' AND (v #>> '{}')::numeric=trunc((v #>> '{}')::numeric)
            THEN RETURN to_jsonb(trunc((v #>> '{}')::numeric)::text); END IF;
        RETURN NULL;
    ELSIF field_name='code' THEN
        IF jsonb_typeof(v)='string' AND t ~ '^[+-]?[0-9]+$' THEN RETURN to_jsonb(t::numeric); END IF;
        IF jsonb_typeof(v)='number' AND (v #>> '{}')::numeric=trunc((v #>> '{}')::numeric) THEN RETURN v; END IF;
        RETURN NULL;
    END IF;
    RETURN v;
END $$;

CREATE FUNCTION ocean_gis.vector_filter_matches(p JSONB, f JSONB, normalized BOOLEAN) RETURNS BOOLEAN
LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS $$
DECLARE op TEXT; field_name TEXT; a JSONB; b JSONB; child JSONB;
BEGIN
    IF f IS NULL OR f='null'::jsonb THEN RETURN true; END IF;
    op:=f->>'op';
    IF op IN ('and','or') THEN
        FOR child IN SELECT value FROM jsonb_array_elements(f->'conditions') LOOP
            IF op='and' AND NOT ocean_gis.vector_filter_matches(p,child,normalized) THEN RETURN false; END IF;
            IF op='or' AND ocean_gis.vector_filter_matches(p,child,normalized) THEN RETURN true; END IF;
        END LOOP;
        RETURN op='and';
    ELSIF op='not' THEN RETURN NOT ocean_gis.vector_filter_matches(p,f->'condition',normalized);
    END IF;
    field_name:=f->>'field'; a:=p->field_name; b:=f->'value';
    IF op='exists' THEN RETURN (a IS NOT NULL)=COALESCE((b #>> '{}')::boolean,true); END IF;
    IF op='missingOrEmpty' THEN RETURN a IS NULL OR a='null'::jsonb
        OR (jsonb_typeof(a)='string' AND btrim(a #>> '{}', E' \t\r\n')=''); END IF;
    IF normalized THEN
        a:=ocean_gis.vector_rule_value(a,field_name);
        IF op!='in' THEN b:=ocean_gis.vector_rule_value(b,field_name); END IF;
    END IF;
    IF a IS NULL THEN RETURN false; END IF;
    IF op='in' THEN
        FOR child IN SELECT value FROM jsonb_array_elements(b) LOOP
            IF normalized THEN child:=ocean_gis.vector_rule_value(child,field_name); END IF;
            IF a=child THEN RETURN true; END IF;
        END LOOP;
        RETURN false;
    ELSIF op='regex' THEN RETURN COALESCE((a #>> '{}') ~ ('^(?:' || (b #>> '{}') || ')$'),false);
    ELSIF op='eq' THEN RETURN COALESCE(a=b,false);
    ELSIF op='ne' THEN RETURN b IS NULL OR a!=b;
    ELSIF jsonb_typeof(a)='number' AND jsonb_typeof(b)='number' THEN
        CASE op
            WHEN 'gt' THEN RETURN (a #>> '{}')::numeric>(b #>> '{}')::numeric;
            WHEN 'gte' THEN RETURN (a #>> '{}')::numeric>=(b #>> '{}')::numeric;
            WHEN 'lt' THEN RETURN (a #>> '{}')::numeric<(b #>> '{}')::numeric;
            WHEN 'lte' THEN RETURN (a #>> '{}')::numeric<=(b #>> '{}')::numeric;
            ELSE RETURN false;
        END CASE;
    END IF;
    RETURN false;
END $$;


-- =========================================================
-- GIS 处理任务
-- =========================================================

CREATE TABLE ocean_gis.gis_processing_task (
    progress_epoch BIGINT NOT NULL DEFAULT 0 CHECK (progress_epoch >= 0),
    id                        BIGINT       PRIMARY KEY,
    task_no                   VARCHAR(64)  NOT NULL,
    task_name                 VARCHAR(200) NOT NULL,
    processing_type           VARCHAR(20)  NOT NULL,
    source_type               VARCHAR(20)  NOT NULL,
    parameters                JSONB        NOT NULL DEFAULT '{}'::jsonb,
    parameter_schema_version  INTEGER      NOT NULL DEFAULT 1,
    request_fingerprint       VARCHAR(64),
    priority                  INTEGER      NOT NULL DEFAULT 0,
    total_count               BIGINT       NOT NULL DEFAULT 0,
    completed_count           BIGINT       NOT NULL DEFAULT 0,
    failed_count              BIGINT       NOT NULL DEFAULT 0,
    task_status               VARCHAR(20)  NOT NULL DEFAULT 'QUEUED',
    error_message             VARCHAR(1000),
    start_time                TIMESTAMP,
    finish_time               TIMESTAMP,
    create_time               TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time               TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted                   INTEGER      NOT NULL DEFAULT 0,
    CONSTRAINT uk_gis_processing_task_no
        UNIQUE (task_no),
    CONSTRAINT ck_gis_processing_task_type
        CHECK (processing_type IN ('TERRAIN', 'IMAGERY', 'VECTOR')),
    CONSTRAINT ck_gis_processing_task_source
        CHECK (source_type IN ('UPLOAD', 'WORKSPACE', 'MANAGED_FILE', 'VECTOR_RESOURCE')),
    CONSTRAINT ck_gis_processing_task_schema_version
        CHECK (parameter_schema_version > 0),
    CONSTRAINT ck_gis_processing_task_counts
        CHECK (total_count >= 0 AND completed_count >= 0 AND failed_count >= 0
            AND completed_count + failed_count <= total_count),
    CONSTRAINT ck_gis_processing_task_deleted
        CHECK (deleted IN (0, 1)),
    CONSTRAINT ck_gis_processing_task_status
        CHECK (task_status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'PARTIAL_FAILED', 'FAILED'))
);

COMMENT ON COLUMN ocean_gis.gis_processing_task.progress_epoch IS '实时进度流代次，重试或快照重建时原子递增';
COMMENT ON TABLE ocean_gis.gis_processing_task IS '静态瓦片生成任务及不可变处理参数快照';
COMMENT ON COLUMN ocean_gis.gis_processing_task.parameters IS '按处理类型保存的完整参数 JSON 快照';

CREATE INDEX idx_gis_processing_task_schedule
    ON ocean_gis.gis_processing_task (priority DESC, create_time)
    WHERE deleted = 0;

CREATE INDEX idx_gis_processing_task_status
    ON ocean_gis.gis_processing_task (task_status, priority DESC, create_time)
    WHERE deleted = 0;

CREATE INDEX idx_gis_processing_task_type
    ON ocean_gis.gis_processing_task (processing_type, source_type, create_time DESC)
    WHERE deleted = 0;

-- =========================================================
-- GIS 处理输入
-- =========================================================

CREATE TABLE ocean_gis.gis_processing_input (
    id              BIGINT       PRIMARY KEY,
    task_id         BIGINT       NOT NULL,
    sequence_no     INTEGER      NOT NULL,
    input_kind      VARCHAR(16)  NOT NULL,
    input_status    VARCHAR(20)  NOT NULL DEFAULT 'READY',
    file_meta_id    BIGINT,
    source_file_meta_id BIGINT,
    source_file_group_id BIGINT,
    source_group_revision BIGINT,
    source_group_snapshot TEXT,
    source_data_set_id BIGINT,
    source_data_set_name VARCHAR(100),
    source_storage_type VARCHAR(20),
    source_storage_key VARCHAR(1000),
    source_locator_type VARCHAR(20) CHECK (source_locator_type IN ('UPLOAD', 'WORKSPACE')),
    source_modified_at BIGINT,
    workspace_code  VARCHAR(64),
    relative_path   VARCHAR(1000),
    storage_key     VARCHAR(1000),
    original_name   VARCHAR(500) NOT NULL,
    extension       VARCHAR(32),
    size_bytes      BIGINT,
    sha256          VARCHAR(64),
    error_message   VARCHAR(1000),
    create_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_gis_processing_input_task
        FOREIGN KEY (task_id) REFERENCES ocean_gis.gis_processing_task (id),
    CONSTRAINT fk_gis_processing_input_file
        FOREIGN KEY (file_meta_id) REFERENCES ocean_gis.gis_file_meta (id),
    CONSTRAINT uk_gis_processing_input_sequence
        UNIQUE (task_id, sequence_no),
    CONSTRAINT ck_gis_processing_input_sequence
        CHECK (sequence_no > 0),
    CONSTRAINT ck_gis_processing_input_kind
        CHECK (input_kind IN ('FILE', 'DIRECTORY')),
    CONSTRAINT ck_gis_processing_input_status
        CHECK (input_status IN ('READY', 'RUNNING', 'CONSUMED', 'FAILED')),
    CONSTRAINT ck_gis_processing_input_size
        CHECK (size_bytes IS NULL OR size_bytes >= 0),
    CONSTRAINT ck_gis_processing_input_locator
        CHECK (
            (source_file_meta_id IS NOT NULL AND source_data_set_id IS NOT NULL
                AND source_locator_type IS NOT NULL
                AND source_data_set_name IS NOT NULL AND storage_key IS NULL
                AND ((source_locator_type = 'UPLOAD' AND source_storage_type IS NOT NULL
                        AND source_storage_key IS NOT NULL AND workspace_code IS NULL
                        AND relative_path IS NULL AND source_modified_at IS NULL)
                    OR (source_locator_type = 'WORKSPACE' AND source_storage_type IS NULL
                        AND source_storage_key IS NULL AND workspace_code IS NOT NULL
                        AND relative_path IS NOT NULL AND source_modified_at IS NOT NULL)))
            OR (source_file_meta_id IS NULL AND file_meta_id IS NULL
                AND source_locator_type IS NULL AND source_modified_at IS NULL
                AND workspace_code IS NOT NULL
                AND relative_path IS NOT NULL AND storage_key IS NULL)
            OR (source_file_meta_id IS NULL AND file_meta_id IS NULL
                AND source_locator_type IS NULL AND source_modified_at IS NULL
                AND workspace_code IS NULL
                AND relative_path IS NULL AND storage_key IS NOT NULL)
        ),
    CONSTRAINT ck_gis_processing_input_live_file
        CHECK (file_meta_id IS NULL OR source_file_meta_id IS NOT NULL),
    CONSTRAINT ck_gis_processing_input_group_snapshot CHECK (
        (file_meta_id IS NULL AND source_file_group_id IS NULL
            AND source_group_revision IS NULL AND source_group_snapshot IS NULL)
        OR (source_file_meta_id IS NOT NULL AND source_file_group_id IS NOT NULL
            AND source_group_revision IS NOT NULL AND source_group_revision >= 0 AND source_group_snapshot IS NOT NULL)),
    CONSTRAINT ck_gis_processing_input_source_storage_type
        CHECK (source_storage_type IS NULL OR source_storage_type IN ('LOCAL', 'MINIO', 'S3'))
);

COMMENT ON TABLE ocean_gis.gis_processing_input IS '处理任务输入快照，统一上传、受控工作空间和已管理文件';
COMMENT ON COLUMN ocean_gis.gis_processing_input.relative_path IS '受控工作空间根目录下的相对路径，禁止保存绝对路径';
COMMENT ON COLUMN ocean_gis.gis_processing_input.file_meta_id IS '仅在数据管理源文件仍需任务执行时保留的实时外键；任务终态后置空';
COMMENT ON COLUMN ocean_gis.gis_processing_input.source_file_meta_id IS '数据管理源文件ID快照，不设外键';
COMMENT ON COLUMN ocean_gis.gis_processing_input.source_data_set_id IS '数据管理源数据集ID快照，不设外键';
COMMENT ON COLUMN ocean_gis.gis_processing_input.source_storage_key IS '任务提交时的源文件存储Key快照';
COMMENT ON COLUMN ocean_gis.gis_processing_input.source_locator_type IS '已管理文件来源快照：UPLOAD或WORKSPACE；直接上传处理或直接工作区处理时为空';
COMMENT ON COLUMN ocean_gis.gis_processing_input.source_modified_at IS '已管理工作区源文件的修改时间快照，Unix毫秒';

CREATE INDEX idx_gis_processing_input_task
    ON ocean_gis.gis_processing_input (task_id, sequence_no);

CREATE INDEX idx_gis_processing_input_file
    ON ocean_gis.gis_processing_input (file_meta_id)
    WHERE file_meta_id IS NOT NULL;

CREATE INDEX idx_gis_processing_input_source_data_set
    ON ocean_gis.gis_processing_input (source_data_set_id, task_id)
    WHERE source_data_set_id IS NOT NULL;

-- =========================================================
-- GIS 静态瓦片集
-- =========================================================

CREATE TABLE ocean_gis.gis_tile_set (
    id              BIGINT        PRIMARY KEY,
    task_id         BIGINT        NOT NULL,
    tile_type       VARCHAR(20)   NOT NULL,
    tile_set_status VARCHAR(20)   NOT NULL DEFAULT 'BUILDING',
    output_key      VARCHAR(1000) NOT NULL,
    target_crs      VARCHAR(100),
    tile_profile    VARCHAR(100),
    output_format   VARCHAR(100),
    min_zoom        INTEGER,
    max_zoom        INTEGER,
    manifest_key    VARCHAR(1000),
    error_message   VARCHAR(1000),
    create_time     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_gis_tile_set_task
        FOREIGN KEY (task_id) REFERENCES ocean_gis.gis_processing_task (id),
    CONSTRAINT uk_gis_tile_set_task UNIQUE (task_id),
    CONSTRAINT uk_gis_tile_set_output UNIQUE (output_key),
    CONSTRAINT ck_gis_tile_set_type
        CHECK (tile_type IN ('TERRAIN', 'IMAGERY', 'VECTOR')),
    CONSTRAINT ck_gis_tile_set_status
        CHECK (tile_set_status IN ('BUILDING', 'READY', 'FAILED')),
    CONSTRAINT ck_gis_tile_set_zoom
        CHECK ((min_zoom IS NULL AND max_zoom IS NULL)
            OR (min_zoom BETWEEN 0 AND 22 AND max_zoom BETWEEN 0 AND 22
                AND min_zoom <= max_zoom))
);

COMMENT ON TABLE ocean_gis.gis_tile_set IS '一次处理任务唯一生成的静态瓦片集';
COMMENT ON COLUMN ocean_gis.gis_tile_set.output_key IS '统一 GIS 存储根目录下的瓦片集 Key：tilesets/{tileSetId}';

CREATE INDEX idx_gis_tile_set_type_status
    ON ocean_gis.gis_tile_set (tile_type, tile_set_status, create_time DESC);

-- =========================================================
-- GIS 静态瓦片集成果归档
-- =========================================================

CREATE TABLE ocean_gis.gis_tile_set_archive (
    progress_epoch BIGINT NOT NULL DEFAULT 0 CHECK (progress_epoch >= 0),
    id                      BIGINT        PRIMARY KEY,
    archive_no              VARCHAR(64)   NOT NULL,
    processing_task_id      BIGINT        NOT NULL,
    tile_set_id             BIGINT        NOT NULL,
    archive_name            VARCHAR(255)  NOT NULL,
    archive_format          VARCHAR(16)   NOT NULL DEFAULT 'ZIP',
    archive_status          VARCHAR(20)   NOT NULL DEFAULT 'QUEUED',
    current_stage           VARCHAR(32),
    total_file_count        BIGINT        NOT NULL DEFAULT 0,
    processed_file_count    BIGINT        NOT NULL DEFAULT 0,
    total_bytes             BIGINT        NOT NULL DEFAULT 0,
    processed_bytes         BIGINT        NOT NULL DEFAULT 0,
    archive_size_bytes      BIGINT        NOT NULL DEFAULT 0,
    storage_key             VARCHAR(1000),
    sha256                  VARCHAR(64),
    operator_id             BIGINT,
    download_count          BIGINT        NOT NULL DEFAULT 0,
    last_download_time      TIMESTAMP,
    error_message           VARCHAR(1000),
    version                 BIGINT        NOT NULL DEFAULT 0,
    start_time              TIMESTAMP,
    finish_time             TIMESTAMP,
    create_time             TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time             TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted                 INTEGER       NOT NULL DEFAULT 0,
    CONSTRAINT uk_gis_tile_set_archive_no UNIQUE (archive_no),
    CONSTRAINT fk_gis_tile_set_archive_task
        FOREIGN KEY (processing_task_id) REFERENCES ocean_gis.gis_processing_task (id),
    CONSTRAINT fk_gis_tile_set_archive_tile_set
        FOREIGN KEY (tile_set_id) REFERENCES ocean_gis.gis_tile_set (id),
    CONSTRAINT ck_gis_tile_set_archive_format
        CHECK (archive_format IN ('ZIP')),
    CONSTRAINT ck_gis_tile_set_archive_status
        CHECK (archive_status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_gis_tile_set_archive_counts
        CHECK (
            total_file_count >= 0
            AND processed_file_count >= 0
            AND processed_file_count <= total_file_count
        ),
    CONSTRAINT ck_gis_tile_set_archive_bytes
        CHECK (
            total_bytes >= 0
            AND processed_bytes >= 0
            AND processed_bytes <= total_bytes
            AND archive_size_bytes >= 0
        ),
    CONSTRAINT ck_gis_tile_set_archive_downloads
        CHECK (download_count >= 0),
    CONSTRAINT ck_gis_tile_set_archive_version
        CHECK (version >= 0),
    CONSTRAINT ck_gis_tile_set_archive_result
        CHECK (
            archive_status <> 'COMPLETED'
            OR (
                storage_key IS NOT NULL
                AND sha256 IS NOT NULL
                AND processed_file_count = total_file_count
                AND processed_bytes = total_bytes
            )
        ),
    CONSTRAINT ck_gis_tile_set_archive_timing
        CHECK (
            (archive_status = 'QUEUED' AND start_time IS NULL AND finish_time IS NULL)
            OR (archive_status = 'RUNNING' AND start_time IS NOT NULL AND finish_time IS NULL)
            OR (
                archive_status IN ('COMPLETED', 'FAILED')
                AND start_time IS NOT NULL
                AND finish_time IS NOT NULL
            )
        ),
    CONSTRAINT ck_gis_tile_set_archive_deleted
        CHECK (deleted IN (0, 1))
);

COMMENT ON COLUMN ocean_gis.gis_tile_set_archive.progress_epoch IS '实时进度流代次，重试或快照重建时原子递增';
COMMENT ON TABLE ocean_gis.gis_tile_set_archive IS 'GIS 静态瓦片集成果归档及其生成状态';
COMMENT ON COLUMN ocean_gis.gis_tile_set_archive.archive_no IS '对外暴露的稳定归档编号';
COMMENT ON COLUMN ocean_gis.gis_tile_set_archive.processing_task_id IS '产生静态瓦片集的处理任务';
COMMENT ON COLUMN ocean_gis.gis_tile_set_archive.tile_set_id IS '被归档的静态瓦片集';
COMMENT ON COLUMN ocean_gis.gis_tile_set_archive.storage_key IS '统一 GIS 存储根目录下的归档文件 Key：tilesets/{tileSetId}/archives/{archiveNo}.zip';
COMMENT ON COLUMN ocean_gis.gis_tile_set_archive.sha256 IS '归档 ZIP 文件的 SHA-256';

CREATE UNIQUE INDEX uk_gis_tile_set_archive_task
    ON ocean_gis.gis_tile_set_archive (processing_task_id)
    WHERE deleted = 0;

CREATE UNIQUE INDEX uk_gis_tile_set_archive_tile_set
    ON ocean_gis.gis_tile_set_archive (tile_set_id)
    WHERE deleted = 0;

CREATE INDEX idx_gis_tile_set_archive_status
    ON ocean_gis.gis_tile_set_archive (archive_status, create_time DESC)
    WHERE deleted = 0;

CREATE INDEX idx_gis_tile_set_archive_create_time
    ON ocean_gis.gis_tile_set_archive (create_time DESC)
    WHERE deleted = 0;

-- =========================================================
-- GIS 瓦片服务发布记录
-- =========================================================

CREATE TABLE ocean_gis.gis_publication (
    id                  BIGINT       PRIMARY KEY,
    service_code        VARCHAR(64)  NOT NULL,
    service_name        VARCHAR(200) NOT NULL,
    service_protocol    VARCHAR(20) NOT NULL,
    source_task_id      BIGINT       REFERENCES ocean_gis.gis_processing_task(id) ON DELETE CASCADE,
    processing_type     VARCHAR(20)  NOT NULL,
    min_zoom            INTEGER,
    max_zoom            INTEGER,
    target_crs          VARCHAR(32),
    tile_matrix_set     VARCHAR(64),
    bounds_wgs84        TEXT,
    style_id            VARCHAR(64),
    style_name          VARCHAR(200),
    public_base_url     VARCHAR(500),
    capabilities_urls   TEXT,
    service_urls        TEXT,
    tile_url_templates  TEXT,
    tile_set_id         BIGINT,
    vector_resource_id  BIGINT REFERENCES ocean_gis.gis_vector_resource(id),
    vector_definition   TEXT,
    data_set_id         BIGINT,
    status              VARCHAR(20)  NOT NULL DEFAULT 'PUBLISHED',
    publish_time        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time         TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted             INTEGER      NOT NULL DEFAULT 0,
    CONSTRAINT uk_gis_publication_code UNIQUE (service_code),
    CONSTRAINT fk_gis_publication_tile_set
        FOREIGN KEY (tile_set_id) REFERENCES ocean_gis.gis_tile_set (id),
    CONSTRAINT fk_gis_publication_data_set
        FOREIGN KEY (data_set_id) REFERENCES ocean_gis.gis_data_set (id) ON DELETE SET NULL,
    CONSTRAINT ck_gis_publication_status
        CHECK (status IN ('PUBLISHED', 'DISABLED')),
    CONSTRAINT ck_gis_publication_source CHECK ((tile_set_id IS NOT NULL) <> (vector_resource_id IS NOT NULL)),
    CONSTRAINT ck_gis_publication_protocol CHECK (
        (tile_set_id IS NOT NULL AND service_protocol IN ('WMTS', 'TMS', 'TERRAIN')) OR
        (vector_resource_id IS NOT NULL AND source_task_id IS NULL
            AND processing_type = 'VECTOR' AND service_protocol = 'WMS')),
    CONSTRAINT ck_gis_publication_deleted
        CHECK (deleted IN (0, 1))
);

COMMENT ON TABLE ocean_gis.gis_publication IS '任务瓦片集或固定矢量数据集的单协议公开发布记录；同一任务每个协议各一条记录';
COMMENT ON COLUMN ocean_gis.gis_publication.service_name IS '可重命名的服务名称';
COMMENT ON COLUMN ocean_gis.gis_publication.service_protocol IS '本记录唯一对外协议：任务 WMTS/TMS/TERRAIN 或数据集 WMS';
COMMENT ON COLUMN ocean_gis.gis_publication.service_code IS '公开服务 URL 中区分图层的稳定编码';
COMMENT ON COLUMN ocean_gis.gis_publication.tile_set_id IS '被发布的静态瓦片集 ID';
COMMENT ON COLUMN ocean_gis.gis_publication.target_crs IS '切片产物实际使用的目标坐标系';
COMMENT ON COLUMN ocean_gis.gis_publication.tile_matrix_set IS '切片产物实际使用的瓦片矩阵集';

CREATE INDEX idx_gis_publication_status
    ON ocean_gis.gis_publication (status, publish_time DESC)
    WHERE deleted = 0;
CREATE UNIQUE INDEX uk_gis_publication_task_protocol
    ON ocean_gis.gis_publication (source_task_id, service_protocol)
    WHERE deleted = 0 AND source_task_id IS NOT NULL;
CREATE INDEX idx_gis_publication_processing_status
    ON ocean_gis.gis_publication (processing_type, status, publish_time DESC)
    WHERE deleted = 0;
COMMENT ON COLUMN ocean_gis.gis_publication.source_task_id IS '发起发布的数据处理任务 ID';
COMMENT ON COLUMN ocean_gis.gis_publication.processing_type IS '原始数据类别；决定记录进入影像、地形或矢量服务列表';

CREATE TABLE ocean_gis.gis_vector_publication_revision (
    publication_id BIGINT NOT NULL REFERENCES ocean_gis.gis_publication(id) ON DELETE CASCADE,
    release_version VARCHAR(64) NOT NULL,
    definition JSONB NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(publication_id,release_version)
);
COMMENT ON TABLE ocean_gis.gis_vector_publication_revision IS '已发布样式组合的不可变版本；共享发布记录的固定瓦片源';
