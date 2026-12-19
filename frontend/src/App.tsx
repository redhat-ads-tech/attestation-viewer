import { useState, useEffect } from 'react';
import {
  Page,
  Masthead,
  MastheadMain,
  MastheadBrand,
  MastheadContent,
  PageSection,
  Title,
  Spinner,
  Alert,
  Button,
  Toolbar,
  ToolbarContent,
  ToolbarItem,
} from '@patternfly/react-core';
import { RegistryIcon, InfoCircleIcon } from '@patternfly/react-icons';
import { ImageList } from './components/ImageList';
import { ImageDetail } from './components/ImageDetail';
import { InfoModal } from './components/InfoModal';
import type { ImageInfo, TagInfo } from './types';

export function App() {
  const [images, setImages] = useState<ImageInfo[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [selectedImage, setSelectedImage] = useState<{ image: ImageInfo; tag: TagInfo } | null>(null);
  const [infoOpen, setInfoOpen] = useState(false);

  useEffect(() => {
    fetch('/api/images')
      .then((res) => {
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        return res.json();
      })
      .then((data: ImageInfo[]) => {
        setImages(data);
        setLoading(false);
      })
      .catch((err) => {
        setError(err.message);
        setLoading(false);
      });
  }, []);

  const handleSelectTag = (image: ImageInfo, tag: TagInfo) => {
    setSelectedImage({ image, tag });
  };

  const handleBack = () => {
    setSelectedImage(null);
  };

  const masthead = (
    <Masthead style={{ backgroundColor: '#151515' }}>
      <MastheadMain>
        <MastheadBrand>
          <span style={{ color: '#fff', fontSize: '18px', fontWeight: 600 }}>
            Attestation Viewer
          </span>
        </MastheadBrand>
      </MastheadMain>
      <MastheadContent>
        <Toolbar>
          <ToolbarContent>
            <ToolbarItem align={{ default: 'alignEnd' }}>
              <Button
                variant="plain"
                onClick={() => setInfoOpen(true)}
                aria-label="System information"
                style={{ color: '#d2d2d2' }}
              >
                <InfoCircleIcon />
              </Button>
            </ToolbarItem>
          </ToolbarContent>
        </Toolbar>
      </MastheadContent>
    </Masthead>
  );

  return (
    <Page masthead={masthead} style={{ backgroundColor: '#151515' }}>
      <PageSection hasBodyWrapper={false} style={{ backgroundColor: '#f0f0f0', padding: '24px', borderRadius: '8px 8px 0 0', marginTop: '4px' }}>
        {selectedImage ? (
          <ImageDetail
            image={selectedImage.image}
            tag={selectedImage.tag}
            onBack={handleBack}
          />
        ) : (
          <>
            <Title headingLevel="h1" size="2xl" style={{ marginBottom: '4px' }}>
              Container Images
            </Title>
            {images.length > 0 && (
              <div style={{ fontSize: '16px', fontWeight: 600, color: '#151515', marginBottom: '16px' }}>
                <RegistryIcon style={{ marginRight: '8px', color: '#6a6e73' }} />
                Registry: {images[0].registry}
              </div>
            )}

            {loading && <Spinner aria-label="Loading images" />}
            {error && (
              <Alert variant="danger" title="Failed to load images">
                {error}
              </Alert>
            )}
            {!loading && !error && (
              <ImageList images={images} onSelectTag={handleSelectTag} />
            )}
          </>
        )}
      </PageSection>
      <InfoModal isOpen={infoOpen} onClose={() => setInfoOpen(false)} />
    </Page>
  );
}
