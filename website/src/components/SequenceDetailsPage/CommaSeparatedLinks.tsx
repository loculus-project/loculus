import React from 'react';

interface CommaSeparatedLinksProps {
    value: string;
    url: string;
}

export const CommaSeparatedLinks: React.FC<CommaSeparatedLinksProps> = ({ value, url }) => {
    const items = value
        .split(',')
        .map((item) => item.trim())
        .filter((item) => item.length > 0);

    return (
        <>
            {items.map((item, index) => (
                <React.Fragment key={`${item}-${index}`}>
                    {index > 0 && ', '}
                    <a href={url.replace('__value__', item)} target='_blank' className='underline'>
                        {item}
                    </a>
                </React.Fragment>
            ))}
        </>
    );
};
