/**
 * Image browser with master-detail layout.
 *
 * Top card: a compact table of all OCI repositories in the registry (from `/v2/_catalog`),
 * each showing the repository path and tag count. Clicking a row selects it.
 *
 * Bottom card: when an image is selected, shows its tags in a detail table with digest,
 * size, and a "View attestations" action that navigates to the ImageDetail view.
 * Before selection, shows a placeholder prompt.
 */
import { useState, useMemo } from 'react';
import {
  Card,
  CardBody,
  CardTitle,
  Label,
  Split,
  SplitItem,
} from '@patternfly/react-core';
import {
  Table,
  Thead,
  Tr,
  Th,
  Tbody,
  Td,
} from '@patternfly/react-table';
import {
  CubeIcon,
  SearchIcon,
  SortAmountDownIcon,
  SortAmountUpIcon,
} from '@patternfly/react-icons';
import type { ImageInfo, TagInfo } from '../types';

interface Props {
  images: ImageInfo[];
  onSelectTag: (image: ImageInfo, tag: TagInfo) => void;
}

function shortDigest(digest: string): string {
  if (!digest) return '';
  const parts = digest.split(':');
  return parts.length > 1 ? parts[1].substring(0, 12) : digest.substring(0, 12);
}

function formatDate(iso: string): string {
  if (!iso) return '-';
  try {
    const d = new Date(iso);
    return d.toLocaleString(undefined, {
      year: 'numeric', month: 'short', day: 'numeric',
      hour: '2-digit', minute: '2-digit',
    });
  } catch {
    return iso;
  }
}

function formatSize(bytes: number): string {
  if (bytes === 0) return '-';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

type SortOrder = 'newest' | 'oldest';

export function ImageList({ images, onSelectTag }: Props) {
  const [selectedRepo, setSelectedRepo] = useState<string | null>(null);
  const [sortOrder, setSortOrder] = useState<SortOrder>('newest');
  const imagesWithTags = images.filter((img) => img.tags && img.tags.length > 0);

  if (imagesWithTags.length === 0) {
    return (
      <Card>
        <CardBody>No container images found in registry.</CardBody>
      </Card>
    );
  }

  const selectedImage = selectedRepo
    ? imagesWithTags.find((img) => img.repository === selectedRepo)
    : null;

  const sortedTags = useMemo(() => {
    if (!selectedImage) return [];
    return [...selectedImage.tags].sort((a, b) => {
      if (!a.created && !b.created) return 0;
      if (!a.created) return 1;
      if (!b.created) return -1;
      return sortOrder === 'newest'
        ? b.created.localeCompare(a.created)
        : a.created.localeCompare(b.created);
    });
  }, [selectedImage, sortOrder]);

  const toggleSort = () => {
    setSortOrder((prev) => (prev === 'newest' ? 'oldest' : 'newest'));
  };

  return (
    <>
      <Card style={{ marginBottom: '16px' }}>
        <CardBody>
          <Table aria-label="Container images" variant="compact">
            <Thead>
              <Tr>
                <Th>Image</Th>
                <Th>Tags</Th>
              </Tr>
            </Thead>
            <Tbody>
              {imagesWithTags.map((image) => (
                <Tr
                  key={image.repository}
                  isClickable
                  isRowSelected={selectedRepo === image.repository}
                  onRowClick={() => setSelectedRepo(image.repository)}
                  style={{ cursor: 'pointer' }}
                >
                  <Td dataLabel="Image">
                    <CubeIcon style={{ marginRight: '8px', color: '#6a6e73' }} />
                    <span style={{ fontWeight: 600 }}>{image.repository}</span>
                  </Td>
                  <Td dataLabel="Tags">
                    <Label color="blue" isCompact>
                      {image.tags.length} tag{image.tags.length !== 1 ? 's' : ''}
                    </Label>
                  </Td>
                </Tr>
              ))}
            </Tbody>
          </Table>
        </CardBody>
      </Card>

      {selectedImage ? (
        <Card>
          <CardTitle>
            <Split hasGutter>
              <SplitItem>
                <CubeIcon style={{ marginRight: '8px', color: '#6a6e73' }} />
              </SplitItem>
              <SplitItem isFilled>
                <span style={{ fontWeight: 600, fontSize: '16px' }}>{selectedImage.repository}</span>
              </SplitItem>
              <SplitItem>
                <Label color="blue">
                  {selectedImage.tags.length} tag{selectedImage.tags.length !== 1 ? 's' : ''}
                </Label>
              </SplitItem>
            </Split>
          </CardTitle>
          <CardBody>
            <Table aria-label={`Tags for ${selectedImage.repository}`} variant="compact">
              <Thead>
                <Tr>
                  <Th>Tag</Th>
                  <Th>
                    <span
                      onClick={toggleSort}
                      style={{
                        cursor: 'pointer',
                        fontWeight: sortOrder === 'oldest' ? 700 : undefined,
                        color: sortOrder === 'oldest' ? '#06c' : undefined,
                      }}
                    >
                      Created{' '}
                      {sortOrder === 'oldest'
                        ? <SortAmountUpIcon style={{ fontSize: '12px' }} />
                        : <SortAmountDownIcon style={{ fontSize: '12px', opacity: 0.4 }} />
                      }
                    </span>
                  </Th>
                  <Th>Digest</Th>
                  <Th>Size</Th>
                  <Th>Actions</Th>
                </Tr>
              </Thead>
              <Tbody>
                {sortedTags.map((tag) => (
                  <Tr
                    key={tag.name}
                    isClickable
                    onRowClick={() => onSelectTag(selectedImage, tag)}
                    style={{ cursor: 'pointer' }}
                  >
                    <Td dataLabel="Tag">
                      <Label color="grey" isCompact>{tag.name}</Label>
                    </Td>
                    <Td dataLabel="Created">
                      <span style={{ fontSize: '13px' }}>{formatDate(tag.created)}</span>
                    </Td>
                    <Td dataLabel="Digest">
                      <code style={{ fontSize: '12px', color: '#151515' }}>
                        {shortDigest(tag.digest)}
                      </code>
                    </Td>
                    <Td dataLabel="Size">{formatSize(tag.size)}</Td>
                    <Td dataLabel="Actions">
                      <SearchIcon style={{ color: '#06c', cursor: 'pointer' }} />
                      <span style={{ marginLeft: '4px', color: '#06c', fontSize: '13px' }}>
                        View attestations
                      </span>
                    </Td>
                  </Tr>
                ))}
              </Tbody>
            </Table>
          </CardBody>
        </Card>
      ) : (
        <Card>
          <CardBody>
            <p style={{ color: '#6a6e73', textAlign: 'center', padding: '24px' }}>
              Select an image above
            </p>
          </CardBody>
        </Card>
      )}
    </>
  );
}
